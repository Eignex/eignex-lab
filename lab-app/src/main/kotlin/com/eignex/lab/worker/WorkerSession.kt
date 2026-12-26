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

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A bounded experiment session. Infrastructure failures exit nonzero; ordinary solver outcomes are committed. */
class WorkerSession(private val api: URI, private val id: String, private val token: String, private val allocation: String,
                    private val identityFile: Path, private val release: String, private val root: Path,
                    private val supervisorSocket: Path, private val launcher: String, private val privateTransport: Boolean = false,
                    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build(),
                    drainFile: Path? = System.getenv("LAB_WORKER_DRAIN_FILE")?.let(Path::of)) {
    init { require(api.scheme == "https" || (api.scheme == "http" && (privateTransport || api.host in setOf("127.0.0.1", "localhost", "::1")))); require(api.userInfo == null && api.rawQuery == null) }
    private val runDeadline = AtomicLong(Long.MAX_VALUE)
    /** Session-level requests use the latest attempt deadline. Owned transfers use their own. */
    private val retryLeaseDeadlines = java.util.concurrent.ConcurrentHashMap<AttemptOwner, Long>()
    private val retries = WorkerRetry()
    private val interruption = WorkerInterruption(drainFile)
    private val lifecycle = WorkerLifecycle()
    @Volatile internal var preparationRecorder: PreparationRecorder? = null
    /** Whether the coordinator decodes zstd result requests, as its registration reply said ([RequestEncoding]). */
    @Volatile internal var encodeResults = false
    /** Whether the coordinator takes compact case records, as its registration reply said ([RecordTransfer]). */
    @Volatile internal var compactRecords = false
    /** Whether the coordinator takes cases' peak memory, as its registration reply said ([RecordTransfer.PEAK_MEMORY]). */
    @Volatile internal var peakMemory = false
    /** Largest decoded preparation commit sent directly to `/commit`; larger ones upload to `/commit-preparation`. */
    internal var preparationDirectLimit: Long = LARGE_RESULT_BYTES.toLong()
    /** Hard ceiling on decoded preparation commit manifests before failing the preparation terminally. */
    internal var preparationCommitLimit: Long = PREPARATION_COMMIT_BYTES
    /** The build provenances this session's coordinator is known to keep, so that each is sent at most once. */
    private val keptProvenances: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private fun leaseRemainingMs(): Long = minOf(interruption.remainingMs(), retryLeaseDeadlines.values.maxOrNull()
        ?.let { (it - System.nanoTime()) / 1_000_000 } ?: Long.MAX_VALUE)
    private fun runRemainingMs(): Long? = runDeadline.get().takeIf { it != Long.MAX_VALUE }?.let { (it - System.nanoTime()) / 1_000_000 }
    private fun checkRun() { if (runRemainingMs()?.let { it <= 0 } == true) throw RunDeadlineExceeded() }
    private val coordinator = CoordinatorClient(api, id, token, allocation, identityFile, client, ::leaseRemainingMs, ::runRemainingMs, ::checkRun) { preparationRecorder }
    private fun <T> retry(ignoreRunDeadline: Boolean = false, transferRemainingMs: (() -> Long)? = null, operation: () -> T): T =
        retries.run({
            minOf(transferRemainingMs?.invoke() ?: leaseRemainingMs(), if (ignoreRunDeadline) Long.MAX_VALUE else runRemainingMs() ?: Long.MAX_VALUE)
        }, waitForStorage = { transferRemainingMs != null }, operation = operation)
    private fun <T> publicationRetry(transferRemainingMs: (() -> Long)? = null, operation: () -> T): T = retries.runWhileOwned({
        minOf(transferRemainingMs?.invoke() ?: leaseRemainingMs(), runRemainingMs() ?: Long.MAX_VALUE)
    }, operation)
    /** Appends what [console] holds past the last accepted offset to the job's files, a chunk at a time. */
    private class ConsoleUpload(val console: WorkerConsole) { var offset = 0L; var unsupported = false }

    private fun uploadConsole(upload: ConsoleUpload) = synchronized(upload) {
        if (upload.unsupported) return@synchronized
        System.out.flush()
        try {
            while (upload.offset < WorkerLogs.MAX_WORKER_BYTES) {
                val bytes = java.io.RandomAccessFile(upload.console.file.toFile(), "r").use { input ->
                    val count = minOf((input.length() - upload.offset).coerceAtLeast(0), WorkerLogs.CHUNK_BYTES.toLong()).toInt()
                    input.seek(upload.offset); ByteArray(count).also { input.readFully(it) }
                }
                if (bytes.isEmpty()) break
                val response = coordinator.request("worker-log?offset=${upload.offset}", "PUT", HttpRequest.BodyPublishers.ofByteArray(bytes))
                val accepted = Json.decodeFromString<UploadReply>(String(response.body())).offset
                require(accepted in upload.offset..upload.offset + bytes.size)
                if (accepted == upload.offset) break
                upload.offset = accepted
            }
        } catch (failure: IllegalStateException) {
            // A coordinator without the route answers 404: stop asking rather than retry every interval.
            if (failure.message?.endsWith("HTTP 404") == true) upload.unsupported = true
        } catch (_: Exception) {
            // Diagnostics only; the next interval resumes from the last accepted offset.
        }
    }

    /** The failure [run] already printed to the uploaded console, which [main] need not print again. */
    @Volatile private var reported: Throwable? = null

    fun run() {
        Files.createDirectories(root)
        val console = ConsoleUpload(WorkerConsole(root.resolve("worker-console.log"), WorkerLogs.MAX_WORKER_BYTES))
        val consoleUploads = Executors.newSingleThreadScheduledExecutor { Thread(it, "worker-console").apply { isDaemon = true } }
        val consoleHook = Thread({
            lifecycle.retire(if (interruption.requested()) WorkerLifecycle.Reason.PROVIDER_INTERRUPTION else WorkerLifecycle.Reason.WORKER_SHUTDOWN)
            uploadConsole(console)
        }, "worker-console-final")
        Runtime.getRuntime().addShutdownHook(consoleHook)
        try {
            consoleUploads.scheduleWithFixedDelay({ uploadConsole(console) }, CONSOLE_UPLOAD_SEC, CONSOLE_UPLOAD_SEC, TimeUnit.SECONDS)
            runSession()
        } catch (failure: Throwable) {
            lifecycle.reason = when (failure) {
                is ExecutionFenced -> WorkerLifecycle.Reason.COORDINATOR_FENCED
                is RunDeadlineExceeded -> WorkerLifecycle.Reason.RUN_DEADLINE
                is LeaseLost -> WorkerLifecycle.Reason.LEASE_LOST
                else -> WorkerLifecycle.Reason.WORKER_FAILURE
            }
            // Printed here, inside the uploaded console, so the job's worker log ends with why the session ended.
            printFailure(failure)
            reported = failure
            throw failure
        } finally {
            lifecycle.retire(if (interruption.requested()) WorkerLifecycle.Reason.PROVIDER_INTERRUPTION else lifecycle.reason)
            consoleUploads.shutdownNow()
            uploadConsole(console)
            runCatching { Runtime.getRuntime().removeShutdownHook(consoleHook) }
            console.console.close()
        }
    }

    private fun runSession() {
        val manifest = retry {
            val reply = coordinator.json("register", Json.encodeToString(WorkerRegistration(release)))
            // An older coordinator names no encodings: its result requests stay raw.
            encodeResults = RequestEncoding.accepted(reply.headers().firstValue(RequestEncoding.ACCEPT_HEADER).orElse(null))
            compactRecords = RecordTransfer.accepted(reply.headers().firstValue(RecordTransfer.HEADER).orElse(null))
            peakMemory = RecordTransfer.accepted(reply.headers().firstValue(RecordTransfer.HEADER).orElse(null), RecordTransfer.PEAK_MEMORY)
            Json.decodeFromString<WorkManifest>(String(reply.body()))
        }
        require(manifest.session == id && manifest.release == release)
        val observation = ResourceObservation.read(manifest.budget)
        lifecycle.registered(observation)
        val cacheRoot = System.getenv("LAB_WORKER_CACHE_ROOT")?.let(Path::of) ?: root
        val gradleCache = GradleCacheProxy.streaming(
            stagingDir = root.resolve("gradle-cache-proxy"),
            fetch = { key, destination -> coordinator.requestToFile("gradle-cache/$key", "GET", destination = destination) },
            store = { key, source -> coordinator.requestToFile("gradle-cache/$key", "PUT", bodyFile = source) },
        )
        // A host whose cache shares a small disk with other data (the lab Mac's SSD) sets smaller caps than a cloud node's.
        fun cacheBytes(name: String, default: Long) = System.getenv(name)?.toLongOrNull()?.takeIf { it > 0 }?.let { it shl 30 } ?: default
        val builds = WorkerBuildCache(cacheRoot.resolve("builds"), ProcessSupervisor(supervisorSocket),
            maxBytes = cacheBytes("LAB_WORKER_BUILD_CACHE_GB", 32L shl 30),
            observeBuild = { stdout, stderr, exit -> preparationRecorder?.build(stdout, stderr, exit) },
            remoteCache = { gradleCache.url }, maxLocalBuilds = 1)
        Thread({
            try { builds.maintain() } catch (_: java.io.IOException) { println("worker build cache cleanup deferred") }
        }, "worker-build-cleanup").apply { isDaemon = true; start() }
        val inputCache = WorkerInputCache(cacheRoot.resolve("inputs"), maxBytes = cacheBytes("LAB_WORKER_INPUT_CACHE_GB", 8L shl 30), builds = builds)
        val workspaceStorage = WorkerWorkspaceStorage(cacheRoot.resolve("workspaces"))
        val executor = IterationExecutor(ProcessSupervisor(supervisorSocket), VerifiedCache(root.resolve("cache")),
            ::download, launcher, if (CliMeasurements.localMacOs) "mac" else "linux", workerArch(),
            builds, inputCache, workspaceStorage.workspaces)
        // Share one CPU budget semaphore across concurrent refill() attempts in this session.
        val sessionCpu = java.util.concurrent.Semaphore(manifest.budget.cpuMillis, true)
        val nativeOwnership = if (CliMeasurements.localMacOs) ProcessSupervisor(supervisorSocket).reserve(requireNotNull(System.getenv("LAB_WORKER_EXPERIMENT"))) else null
        val resourcesStarted = System.nanoTime()
        // Resource evidence goes under an attempt still running when there is one, else under the last that ran.
        val resourceOwners = java.util.concurrent.ConcurrentLinkedDeque<AttemptOwner>()
        val lastOwner = AtomicReference<AttemptOwner?>()
        fun checkpoint(retirement: String? = null) {
            val owner = resourceOwners.peekLast() ?: lastOwner.get() ?: return
            runCatching {
                val sample = ResourceCheckpoint((System.nanoTime() - resourcesStarted) / 1_000_000,
                    observation.budget, observation.enforcement, observation.cpuMax, observation.memoryMax,
                    ResourceObservation.counters(), "worker-cumulative-lower-bound", retirement)
                coordinator.json("resource-checkpoint", Json.encodeToString(WorkerResourceCheckpoint(owner, sample)))
            } // Evidence has a short single-request timeout; it must never block work recovery.
        }
        val resourceReporter = Executors.newSingleThreadScheduledExecutor { Thread(it, "worker-resources").apply { isDaemon = true } }
        val shutdownHook = Thread({ checkpoint(if (interruption.requested()) "provider-interruption" else "worker-shutdown") }, "worker-retirement")
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        resourceReporter.scheduleWithFixedDelay({ checkpoint() }, 0, 5, TimeUnit.SECONDS)
        try {
        /** Runs [claim] to its accepted commit; false when the session must end after it. */
        fun attempt(claim: IterationClaim): Boolean {
            lifecycle.claimed = true
            val deadline = AtomicLong(0)
            fun renew() {
                val start = System.nanoTime()
                val lease = Json.decodeFromString<LeaseReply>(String(coordinator.json("renew", Json.encodeToString(claim.owner)).body()))
                require(lease.leaseMs in 10_001..ExecutionStore.LEASE_MS)
                require((lease.runRemainingMs != null) == (Experiments.runTimeoutSec(manifest.experiment) != null)) { "run deadline missing from lease" }
                lease.runRemainingMs?.let { allowance ->
                    val candidate = start + allowance.coerceAtLeast(0) * 1_000_000
                    runDeadline.updateAndGet { minOf(it, candidate) }
                }
                // The lease starts no earlier than request dispatch. Network latency consumes our local allowance.
                deadline.set(start + (lease.leaseMs - 10_000) * 1_000_000)
                // Only while the attempt runs: a renewal finishing after it ended must not bound later retries.
                retryLeaseDeadlines.computeIfPresent(claim.owner) { _, _ -> deadline.get() }
            }
            retryLeaseDeadlines[claim.owner] = Long.MAX_VALUE
            resourceOwners.add(claim.owner)
            try { retry { renew() } } catch (failure: Throwable) {
                retryLeaseDeadlines.remove(claim.owner); resourceOwners.remove(claim.owner); throw failure
            }
            lastOwner.set(claim.owner)
            checkpoint()
            val heartbeat = Executors.newSingleThreadScheduledExecutor { Thread(it, "worker-lease").apply { isDaemon = true } }
            heartbeat.scheduleWithFixedDelay({
                try { renew() } catch (_: ExecutionFenced) {
                    deadline.set(0)
                    retryLeaseDeadlines.computeIfPresent(claim.owner) { _, _ -> 0L }
                } catch (_: Exception) { /* Existing monotonic deadline remains authoritative. */ }
            }, 10, 10, TimeUnit.SECONDS)
            fun remaining() = minOf(interruption.remainingMs(), (deadline.get() - System.nanoTime()) / 1_000_000)
            fun phase(value: String) {
                if (remaining() <= 0) throw LeaseLost("attempt lease ended")
                retry(transferRemainingMs = ::remaining) {
                    coordinator.json("phase", Json.encodeToString(WorkerPhase(claim.owner, value)), transferRemainingMs = ::remaining)
                }
            }
            fun reportProgress(trace: PreparationTrace) {
                runCatching { coordinator.json("preparation-progress", Json.encodeToString(WorkerPreparationProgress(claim.owner, trace.snapshot()))) }
            }
            val directory = root.resolve("attempts/${claim.owner.iteration.replace(':', '-')}-${claim.owner.generation}")
            val solveStaging = AtomicReference<PreparationTrace?>()
            val logs = streamLogs(claim, directory) { solveStaging.get()?.let(::reportProgress) }
            val diagnosticsSent = java.util.concurrent.atomic.AtomicBoolean()
            fun retainDiagnostics() {
                if (manifest.preparationTimeoutSec != null || !Files.isDirectory(directory) || !diagnosticsSent.compareAndSet(false, true)) return
                runCatching { deadlineDiagnostics(claim, directory, observation) }
                    .onFailure { println("worker deadline diagnostics unavailable: ${it.javaClass.simpleName}") }
            }
            val diagnosticHook = Thread({
                if (runRemainingMs()?.let { it <= 0 } == true) retainDiagnostics()
            }, "worker-deadline-diagnostics")
            Runtime.getRuntime().addShutdownHook(diagnosticHook)
            var fenced = false
            try {
                val preparationStarted = System.nanoTime()
                var executionStarted = preparationStarted
                phase("preparing")
                val preparationDeadline = manifest.preparationTimeoutSec?.let { System.nanoTime() + TimeUnit.SECONDS.toNanos(it) }
                val preparationRemaining: (() -> Long)? = preparationDeadline?.let { expires ->
                    { minOf(remaining(), (expires - System.nanoTime()) / 1_000_000) }
                }
                val result = if (preparationRemaining != null) {
                    val trace = PreparationTrace()
                    val recorder = PreparationRecorder(observation, trace)
                    preparationRecorder = recorder
                    val nextDiagnostic = AtomicLong(0)
                    fun reportDiagnostics() { runCatching {
                        coordinator.json("preparation-diagnostics", Json.encodeToString(WorkerPreparationDiagnostics(claim.owner,
                            recorder.snapshot(leaseRemainingMs(), runRemainingMs()))))
                    } }
                    val reporter = Executors.newSingleThreadScheduledExecutor { Thread(it, "preparation-progress").apply { isDaemon = true } }
                    fun reportPreparation() {
                        reportProgress(trace)
                        val at = System.nanoTime()
                        val next = nextDiagnostic.get()
                        if (at >= next && nextDiagnostic.compareAndSet(next, at + 5_000_000_000)) reportDiagnostics()
                    }
                    reporter.scheduleWithFixedDelay(::reportPreparation, 0, 1, TimeUnit.SECONDS)
                    try {
                        val signature = sessionInputSignature(claim.owner, preparationRemaining)
                        val preparationBuilds = BuildArchives.worker(publishSignature = signature)
                        val preparation = InputSigningRelay(signature).use { relay ->
                            PreparationExecutor(ProcessSupervisor(supervisorSocket), VerifiedCache(root.resolve("cache")),
                                builds, { download(it, trace, preparationRemaining, signature) }, if (CliMeasurements.localMacOs) "mac" else "linux", workerArch(),
                                SharedInputs.environment(publishSignature = signature), relay.address, inputCache, workspaceStorage.workspaces, trace, archives = WorkerArchiveCache(cacheRoot.resolve("archives")),
                                nativeTrees = NativePreparedTrees.environment(), nativeJob = System.getenv("LAB_WORKER_EXPERIMENT")?.toLong(),
                                acceptedBuilds = preparationBuilds?.let { regional -> object : AcceptedBuildStore {
                                    // One request: an unreachable store makes the hint a miss, not a wait.
                                    override fun holds(bundle: WorkerBundle) = regional.size(bundle.sha256) != null
                                    override fun open(bundle: WorkerBundle) = regionalDownload(bundle, trace, preparationRemaining, signature)
                                } })
                                .run(manifest, directory, ::runRemainingMs, ::remaining, selectProblems = { selected ->
                                    retry(transferRemainingMs = preparationRemaining) {
                                        val body = Json.encodeToString(WorkerSelection(claim.owner, selected))
                                        Json.decodeFromString<List<List<Problem>>>(String(coordinator.json("selection", body,
                                            transferRemainingMs = preparationRemaining, encode = encodeResults).body()))
                                    }
                                }, cachedSelections = { keys ->
                                    retry(transferRemainingMs = preparationRemaining) {
                                        val body = Json.encodeToString(WorkerBenchSelections(claim.owner, keys))
                                        Json.decodeFromString<List<BenchSelectionEntry>>(String(coordinator.json("bench-selections", body, transferRemainingMs = preparationRemaining).body()))
                                    }
                                }, preparationDeadline = preparationDeadline) { file ->
                                    val regional = if (file.fileName.toString().endsWith(".zip")) preparationBuilds else null
                                    // A store that refuses the archive (not yet granted, say) leaves it to the coordinator.
                                    regional?.let { runCatching { publishBuild(it, file, trace) }
                                        .onFailure { failure -> println("regional build archive refused, using the coordinator: ${failure.message}") }.getOrNull() }
                                        ?: upload(file, claim.owner, reusable = file.fileName.toString().endsWith(".zip"),
                                            trace = trace, transferRemainingMs = preparationRemaining)
                                }
                        }
                        reportPreparation()
                        IterationResult(emptyList(), artifacts = preparation.artifacts, preparation = preparation)
                    } catch (failure: Exception) {
                        recorder.failed(failure)
                        throw failure
                    } finally {
                        reporter.shutdownNow()
                        reportDiagnostics()
                        preparationRecorder = null
                    }
                } else {
                    val trace = PreparationTrace()
                    solveStaging.set(trace)
                    val signature = sessionInputSignature(claim.owner, ::remaining)
                    executor.run(manifest.copy(budget = manifest.budget.copy(parallel = claim.parallel)), claim.indices, directory,
                        allocation, claim.owner.generation,
                        prepared = {
                            solveStaging.set(null)
                            phase("executing")
                            executionStarted = System.nanoTime()
                        },
                        starting = { case ->
                            retry(transferRemainingMs = ::remaining) {
                                coordinator.json("progress", Json.encodeToString(WorkerProgress(claim.owner, case.index)), transferRemainingMs = ::remaining)
                            }
                        },
                        remainingRunMs = ::runRemainingMs, trace = trace,
                        attemptInput = { bundle, staging -> download(bundle, staging, ::remaining, signature) },
                        inputSignature = signature, sessionCpu = sessionCpu,
                        remainingLeaseMs = ::remaining)
                }
                val outputStarted = System.nanoTime()
                phase("uploading")
                val outputs = linkedMapOf<String, Path>()
                for (case in result.cases) {
                    for (suffix in listOf("out", "err", "exit", "termination")) {
                        val name = "${case.index}.$suffix"; val file = directory.resolve(name)
                        if (Files.isRegularFile(file)) outputs[name] = file
                    }
                    val cases = directory.resolve("cases/${case.index}")
                    if (Files.isDirectory(cases)) Files.walk(cases).use { files -> files.filter(Files::isRegularFile).forEach { file ->
                        val name = directory.relativize(file).toString().replace('\\', '/'); outputs[name] = file
                    } }
                }
                val resourceFile = directory.resolve("resource-observation.json")
                Files.writeString(resourceFile, Json.encodeToString(observation.copy(counters = ResourceObservation.counters(),
                    iterationParallel = claim.parallel, iterationCases = claim.indices.size)))
                outputs["nomad/${claim.owner.iteration.replace(':', '-')}-${claim.owner.generation}-resources.json"] = resourceFile
                val mode = commitResult(claim.owner, result, outputs, preparationRemaining, ::remaining)
                println("worker timing: session=$id iteration=${claim.owner.iteration} preparation=${manifest.preparationTimeoutSec != null} stagingMs=${(executionStarted - preparationStarted) / 1_000_000} executionMs=${(outputStarted - executionStarted) / 1_000_000} outputMs=${(System.nanoTime() - outputStarted) / 1_000_000} outputBytes=${outputs.values.sumOf(Files::size)} mode=$mode")
                // Only the durable acceptance acknowledgement permits removing the private worktree and captures.
                logs.close()
                deleteTree(directory)
                return !result.runTimedOut
            } catch (_: RunDeadlineExceeded) {
                lifecycle.reason = WorkerLifecycle.Reason.RUN_DEADLINE
                retry(ignoreRunDeadline = true, transferRemainingMs = ::remaining) { coordinator.json("run-timeout", Json.encodeToString(claim.owner), transferRemainingMs = ::remaining) }
                return false
            } catch (failure: ExecutionFenced) {
                fenced = true
                throw failure
            } catch (failure: WorkerBuildFailure) {
                lifecycle.reason = WorkerLifecycle.Reason.WORKER_FAILURE
                System.err.println("worker: WorkerBuildFailure: ${failure.detail.replace(Regex("\\s+"), " ").trim().take(PreparationDiagnostics.ERROR_CHARS)}")
                if (interruption.requested()) return false
                retry(transferRemainingMs = ::remaining) { coordinator.json("build-failed", Json.encodeToString(WorkerBuildError(claim.owner, failure.detail)), transferRemainingMs = ::remaining) }
                return false
            } finally {
                // Normal upload requests and heartbeats stay fenced. This separate route can only retain
                // bounded diagnostic files for a run-timeout attempt, never accept or revive its row.
                if (fenced || runRemainingMs()?.let { it <= 0 } == true) retainDiagnostics()
                runCatching { Runtime.getRuntime().removeShutdownHook(diagnosticHook) }
                logs.close(); deadline.set(0); heartbeat.shutdownNow()
                retryLeaseDeadlines.remove(claim.owner); resourceOwners.remove(claim.owner)
                // Clean up attempt scratch/worktrees on failed, fenced, or timed-out attempts too.
                try { if (Files.exists(directory)) deleteTree(directory) } catch (_: Exception) {}
            }
        }
        if (manifest.preparationTimeoutSec != null) {
            var heldSince: Long? = null
            while (true) {
                if (interruption.requested()) return
                val response = retry { coordinator.json("claim", """{"wait":true}""") }
                if (response.statusCode() == 204) { lifecycle.reason = WorkerLifecycle.Reason.NO_WORK; return }
                if (response.statusCode() == 202) {
                    // Journal pressure: keep this session and its warm workspaces, but not indefinitely.
                    val started = heldSince ?: System.nanoTime().also { heldSince = it }
                    if (System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(MAX_SOLVE_WAIT_MS)) {
                        lifecycle.reason = WorkerLifecycle.Reason.ADMISSION_WAIT_EXHAUSTED; return
                    }
                    Thread.sleep(solveWaitMs(response))
                    continue
                }
                heldSince = null
                if (!attempt(Json.decodeFromString<IterationClaim>(String(response.body())))) return
            }
        } else refill(manifest.budget.parallel, ::attempt)
        } catch (failure: Exception) {
            // A known provider withdrawal is routine replacement, never a deterministic build poison pill.
            if (!interruption.requested()) throw failure
            System.err.println("worker: interrupted during failure: ${formatFailure(failure)}")
        } finally {
            resourceReporter.shutdownNow()
            checkpoint(if (interruption.requested()) "provider-interruption" else null)
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            try { nativeOwnership?.close() } finally { try { workspaceStorage.close() } finally { gradleCache.close() } }
        }
    }

    private fun solveWaitMs(response: HttpResponse<ByteArray>): Long =
        runCatching { Json.decodeFromString<SolveWait>(String(response.body())).retryMs }.getOrDefault(5_000L).coerceIn(1_000L, 30_000L)

    /** At most five seconds collecting bounded files and one five-second request; no work or upload retries. */
    internal fun deadlineDiagnostics(claim: IterationClaim, directory: Path, observation: ResourceObservation) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        Files.writeString(directory.resolve("resource-observation.json"), Json.encodeToString(observation.copy(
            counters = ResourceObservation.counters(), iterationParallel = claim.parallel, iterationCases = claim.indices.size)))
        val body = WorkerDiagnostics.collect(directory, claim.indices) { (until - System.nanoTime()) / 1_000_000 }
        coordinator.json("deadline-diagnostics", Json.encodeToString(body), claim.owner)
    }

    /**
     * A solve session's attempts side by side, [slots] cases at once: whenever one ends, the session asks again under a
     * fresh claim name for the next whole row its free slots hold, instead of waiting for every row it holds to finish.
     * Each attempt still runs all arms of its row here and commits them together. A coordinator that leaves the name out
     * of its reply claims one attempt at a time, and so does this session then. After a failure or an attempt that ends
     * the session, it claims no more, lets the others finish and commit, and then ends as that attempt said.
     */
    internal fun refill(slots: Int, attempt: (IterationClaim) -> Boolean) {
        val finished = java.util.concurrent.LinkedBlockingQueue<Pair<AttemptOwner, Result<Boolean>>>()
        val running = linkedMapOf<AttemptOwner, Int>()
        val threads = Executors.newCachedThreadPool { Thread(it, "worker-attempt").apply { isDaemon = true } }
        var name = claimName()
        var oneAtATime = false
        var stopping = false
        var failure: Throwable? = null
        var nextClaim = System.nanoTime()
        var heldSince: Long? = null
        try {
            while (true) {
                if (interruption.requested()) stopping = true
                val mayClaim = !stopping && failure == null && running.values.sum() < slots && !(oneAtATime && running.isNotEmpty())
                if (mayClaim && System.nanoTime() - nextClaim >= 0) try {
                    val response = retry { coordinator.json("claim", Json.encodeToString(ClaimRequest(wait = true, claim = name))) }
                    when (response.statusCode()) {
                        // Nothing fits now: ask again when a row ends, or after a while for rows other sessions give back.
                        204 -> if (running.isEmpty()) break else nextClaim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REFILL_POLL_MS)
                        202 -> {
                            // Journal pressure: keep this session and its warm workspaces, but not idle indefinitely.
                            val started = heldSince ?: System.nanoTime().also { heldSince = it }
                            if (running.isEmpty() && System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(MAX_SOLVE_WAIT_MS)) break
                            nextClaim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(solveWaitMs(response))
                        }
                        else -> {
                            heldSince = null
                            val claim = Json.decodeFromString<IterationClaim>(String(response.body()))
                            if (claim.claim != name) oneAtATime = true
                            name = claimName()
                            if (claim.owner in running) nextClaim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REFILL_POLL_MS)
                            else {
                                running[claim.owner] = claim.parallel
                                threads.execute { finished.put(claim.owner to runCatching { attempt(claim) }) }
                            }
                            continue
                        }
                    }
                } catch (error: Exception) {
                    if (error is InterruptedException) throw error
                    failure = error; stopping = true
                }
                if (running.isEmpty()) {
                    if (!mayClaim) break
                    Thread.sleep(((nextClaim - System.nanoTime()) / 1_000_000).coerceIn(0, REFILL_POLL_MS))
                    continue
                }
                val waitMs = if (mayClaim) ((nextClaim - System.nanoTime()) / 1_000_000).coerceIn(1, REFILL_POLL_MS) else REFILL_POLL_MS
                val (owner, outcome) = finished.poll(waitMs, TimeUnit.MILLISECONDS) ?: continue
                running.remove(owner)
                nextClaim = System.nanoTime()
                outcome.onSuccess { if (!it) stopping = true }
                    .onFailure { error -> failure?.addSuppressed(error) ?: run { failure = error } }
            }
        } finally { threads.shutdown() }
        failure?.let { throw it }
    }

    private fun claimName(): String = ExecutionStore.token().take(32)

    private fun streamLogs(claim: IterationClaim, directory: Path, reportStaging: () -> Unit): AutoCloseable {
        val offsets = mutableMapOf<String, Long>()
        val service = Executors.newSingleThreadScheduledExecutor { Thread(it, "worker-output").apply { isDaemon = true } }
        service.scheduleWithFixedDelay({
            reportStaging()
            for (index in claim.indices) for (stream in listOf("out", "err")) {
                if (Thread.currentThread().isInterrupted) return@scheduleWithFixedDelay
                val name = "$index.$stream"; val path = directory.resolve(name)
                val offset = offsets[name] ?: 0
                if (!Files.isRegularFile(path) || offset >= WorkerLogs.MAX_BYTES) continue
                runCatching {
                    val bytes = java.io.RandomAccessFile(path.toFile(), "r").use { input ->
                        val count = minOf((input.length() - offset).coerceAtLeast(0), WorkerLogs.CHUNK_BYTES.toLong()).toInt()
                        input.seek(offset); ByteArray(count).also { input.readFully(it) }
                    }
                    if (bytes.isNotEmpty()) {
                        // Each chunk is encoded on its own; offsets stay those of the raw output.
                        val encoded = if (encodeResults) RequestEncoding.encode(bytes) else null
                        val response = coordinator.request("logs/$index/$stream?offset=$offset", "PUT", HttpRequest.BodyPublishers.ofByteArray(encoded ?: bytes),
                            claim.owner, encoding = encoded?.let { RequestEncoding.ZSTD })
                        val accepted = Json.decodeFromString<UploadReply>(String(response.body())).offset
                        require(accepted in offset..minOf(offset + bytes.size, WorkerLogs.MAX_BYTES)); offsets[name] = accepted
                    }
                } // Provisional output retries independently; accepted artifacts still transfer in full.
            }
        }, 0, LIVE_LOG_INTERVAL_SEC, TimeUnit.SECONDS)
        return AutoCloseable { service.shutdownNow() }
    }

    private fun sessionInputSignature(owner: AttemptOwner, transferRemainingMs: (() -> Long)? = null): (InputSignature) -> SignedInput = { input ->
        retry(transferRemainingMs = transferRemainingMs) {
            val payload = Json.encodeToString(InputSignature.serializer(), input)
            Json.decodeFromString<SignedInput>(String(coordinator.json("input-signature", payload, owner, transferRemainingMs).body()))
        }
    }

    /** Range retries retain only one response chunk. Extraction verifies the entire object and every file as it writes. */
    internal fun download(bundle: WorkerBundle): java.io.InputStream = download(bundle, null)
    private fun download(bundle: WorkerBundle, trace: PreparationTrace?, transferRemainingMs: (() -> Long)? = null,
                         inputSignature: ((InputSignature) -> SignedInput)? = null): java.io.InputStream =
        regionalDownload(bundle, trace, transferRemainingMs, inputSignature) ?: coordinatorDownload(bundle, trace, transferRemainingMs)

    private val regionalBuilds: BuildArchives? by lazy { BuildArchives.worker() }

    /** A build archive from the regional store when this cloud worker can reach it; null leaves it to the coordinator. */
    private fun regionalDownload(bundle: WorkerBundle, trace: PreparationTrace?, transferRemainingMs: (() -> Long)? = null,
                                 inputSignature: ((InputSignature) -> SignedInput)? = null): java.io.InputStream? {
        // Coordinator-published sources carry their build recipe; only built archives go to the regional store.
        val builds = if (inputSignature != null) BuildArchives.worker(publishSignature = inputSignature) else regionalBuilds
        val regional = builds?.takeIf { bundle.build == null && bundle.tree == null } ?: return null
        val remaining: () -> Long = transferRemainingMs ?: {
            minOf(leaseRemainingMs(), runRemainingMs() ?: Long.MAX_VALUE)
        }
        val retries = InputRequestRetry(backoff = Backoff(attempts = 4, baseMs = 200, maxMs = 2_000))
        Files.createDirectories(root)
        val file = Files.createTempFile(root, ".build-", ".zip")
        val fetched = runCatching {
            checkRun()
            val present = retries.run("build-size", ::checkRun) { regional.size(bundle.sha256, remaining) }
            if (present == null) false
            else {
                fun fetchArchive() = retries.run("build-download", ::checkRun) { regional.get(bundle.sha256, file, remaining) }
                if (trace != null) trace.step("download", ::fetchArchive) else fetchArchive()
                true
            }
        }.getOrElse { failure ->
            if (failure is ExecutionFenced || failure is RunDeadlineExceeded || failure is InterruptedException) {
                Files.deleteIfExists(file)
                throw failure
            }
            println("regional build archive unavailable, using the coordinator: ${failure.message}")
            false
        }
        if (!fetched) { Files.deleteIfExists(file); return null }
        // Extraction verifies the whole archive against [bundle] as it reads it.
        return object : java.io.FilterInputStream(Files.newInputStream(file)) {
            override fun close() { try { super.close() } finally { Files.deleteIfExists(file) } }
        }
    }

    private fun coordinatorDownload(bundle: WorkerBundle, trace: PreparationTrace?, transferRemainingMs: (() -> Long)?): java.io.InputStream = object : java.io.InputStream() {
        private var chunk = java.io.ByteArrayInputStream(byteArrayOf())
        private var offset = 0L
        private var total: Long? = null
        private var closed = false
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        override fun read(buffer: ByteArray, start: Int, length: Int): Int {
            java.util.Objects.checkFromIndexSize(start, length, buffer.size)
            check(!closed) { "input stream closed" }; checkRun()
            if (length == 0) return 0
            if (chunk.available() == 0) {
                if (total == offset) return -1
                fun transfer() = retry(transferRemainingMs = transferRemainingMs) {
                    coordinator.request("inputs/${bundle.sha256}", range = offset, transferRemainingMs = transferRemainingMs)
                }
                val response = trace?.step("download", ::transfer) ?: transfer()
                val range = requireNotNull(response.headers().firstValue("Content-Range").orElse(null))
                val match = requireNotNull(Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range))
                val from = match.groupValues[1].toLong(); val end = match.groupValues[2].toLong(); val size = match.groupValues[3].toLong()
                require(from == offset && size in 1..32L*1024*1024*1024 && end < size &&
                    end - from + 1 == response.body().size.toLong() && response.body().size in 1..8*1024*1024)
                require(total == null || total == size) { "input size changed between ranges" }
                total = size; offset = end + 1
                chunk = java.io.ByteArrayInputStream(response.body())
            }
            return chunk.read(buffer, start, length)
        }
        override fun close() { closed = true; chunk = java.io.ByteArrayInputStream(byteArrayOf()) }
    }
    /** A cloud worker's uploads of large solve outputs to the regional store; null keeps every output going to the coordinator. */
    internal var resultBlobs: ResultBlobs.Uploader? = ResultBlobs.worker()
    /** Set once this session's coordinator refused regional outputs it was sent, so later results skip the wasted uploads. */
    @Volatile private var regionalResultsRefused = false

    internal fun commitResult(owner: AttemptOwner, measured: IterationResult, offeredFiles: Map<String, Path>,
                              preparationRemaining: (() -> Long)? = null, attemptRemaining: (() -> Long)? = null): String {
        val transferRemaining = preparationRemaining ?: attemptRemaining
        val offered = if (peakMemory) measured else measured.copy(cases = measured.cases.map { it.copy(maxRssKiB = null) })
        val (result, files) = if (compactRecords && offered.preparation == null) compactTransfer(owner, offered, offeredFiles, transferRemaining) else offered to offeredFiles
        val hashes = mutableMapOf<Path, String>()
        val regional = if (result.preparation == null) publishResultBlobs(owner, files, hashes, transferRemaining) else emptyMap()
        if (regional.isNotEmpty()) try {
            return commitOutputs(owner, result.copy(regionalBlobs = regional), files, hashes, transferRemaining) + "+regional"
        } catch (failure: RegionalResultRefused) {
            println("regional outputs refused, sending them to the coordinator: ${failure.message}")
            regionalResultsRefused = true
        }
        return commitOutputs(owner, result, files, hashes, transferRemaining)
    }

    /**
     * [result] and [files] as a coordinator that takes compact records is sent them ([RecordTransfer]): each record that
     * inflates back to itself compacted, its build provenance sent ahead unless the coordinator keeps it, and each case's
     * `out/result.json` that its record holds whole left for the coordinator to write.
     */
    private fun compactTransfer(owner: AttemptOwner, result: IterationResult, files: Map<String, Path>,
                                transferRemainingMs: (() -> Long)? = null): Pair<IterationResult, Map<String, Path>> {
        val sent = LinkedHashMap(files)
        val provenances = linkedMapOf<String, String>()
        val cases = result.cases.map { case ->
            val record = case.record ?: return@map case
            val compact = RecordTransfer.compact(record)
            compact?.provenance?.let { (sha, json) -> provenances[sha] = json }
            val name = RecordTransfer.resultName(case.index)
            val derived = sent[name]?.let { RecordTransfer.derives(record, it) } == true
            if (derived) sent.remove(name)
            case.copy(record = compact?.text ?: record, compactRecord = compact != null, derivedResult = derived)
        }
        for ((sha, json) in provenances) {
            if (sha in keptProvenances) continue
            val kept = publicationRetry(transferRemainingMs) { coordinator.request("provenances/$sha", owner = owner, transferRemainingMs = transferRemainingMs) }.statusCode() in 200..299
            if (!kept) {
                val bytes = json.toByteArray()
                val encoded = if (encodeResults) RequestEncoding.encode(bytes) else null
                publicationRetry(transferRemainingMs) {
                    coordinator.request("provenances/$sha", "PUT", HttpRequest.BodyPublishers.ofByteArray(encoded ?: bytes), owner,
                        transferRemainingMs = transferRemainingMs, encoding = encoded?.let { RequestEncoding.ZSTD })
                }
            }
            keptProvenances += sha
        }
        return result.copy(cases = cases) to sent
    }

    /**
     * Store this solve's outputs of at least the uploader's threshold in the regional store, each with a PUT the session
     * signs, and return them by hash to size. The first failure stops the rest: those outputs go to the coordinator.
     */
    private fun publishResultBlobs(owner: AttemptOwner, files: Map<String, Path>, hashes: MutableMap<Path, String>,
                                   transferRemainingMs: (() -> Long)? = null): Map<String, Long> {
        val uploader = resultBlobs?.takeUnless { regionalResultsRefused } ?: return emptyMap()
        val published = linkedMapOf<String, Long>()
        for (file in files.values.distinct()) {
            val size = Files.size(file)
            if (size < uploader.minBytes || size > ResultBlobs.MAX_BYTES) continue
            val sha = hashes.getOrPut(file) { hashFile(file) }
            if (sha in published) continue
            try {
                val remaining = { minOf(transferRemainingMs?.invoke() ?: leaseRemainingMs(), runRemainingMs() ?: Long.MAX_VALUE) }
                retry(transferRemainingMs = transferRemainingMs) { uploader.put(file, sha, size, remaining) { signature -> resultSignature(owner, signature, transferRemainingMs) } }
                published[sha] = size
            } catch (failure: Exception) {
                if (failure is ExecutionFenced || failure is RunDeadlineExceeded || failure is LeaseLost || failure is InterruptedException) throw failure
                if (failure is RegionalResultRefused) regionalResultsRefused = true
                println("regional output upload refused, sending it to the coordinator: ${failure.javaClass.simpleName}: ${failure.message}")
                break
            }
        }
        return published
    }

    /** One signing request: a refusal ([RegionalResultRefused]) is answered by sending the output to the coordinator instead. */
    private fun resultSignature(owner: AttemptOwner, signature: InputSignature, transferRemainingMs: (() -> Long)? = null): SignedInput {
        val payload = Json.encodeToString(InputSignature.serializer(), signature)
        return Json.decodeFromString<SignedInput>(String(coordinator.request("input-signature", "POST", HttpRequest.BodyPublishers.ofString(payload), owner = owner, transferRemainingMs = transferRemainingMs).body()))
    }

    private fun commitOutputs(owner: AttemptOwner, result: IterationResult, files: Map<String, Path>, hashes: MutableMap<Path, String>,
                              transferRemainingMs: (() -> Long)? = null): String {
        val outputs = result.artifacts.toMutableMap()
        val sources = linkedMapOf<String, Path>()
        if (result.preparation == null) {
            for ((name, file) in files) outputs[name] = hashes.getOrPut(file) { hashFile(file) }
            // By name, so each case's files sit side by side and an encoded body matches a result against the record it embeds.
            for ((_, file) in files.entries.sortedBy { it.key }) {
                val sha = hashes.getValue(file)
                if (sha !in result.regionalBlobs) sources.putIfAbsent(sha, file)
            }
        }
        val uniqueBytes = sources.values.sumOf(Files::size)
        // Transport limits count distinct blobs, not all the artifact names that may refer to the same bytes.
        fun commitInline(): Boolean {
            if (result.preparation != null || sources.size > INLINE_FILES || uniqueBytes > INLINE_BYTES) return false
            val blobs = sources.mapValues { Base64.getEncoder().encodeToString(Files.readAllBytes(it.value)) }
            val body = Json.encodeToString(WorkerInlineCommit(owner, result.copy(artifacts = outputs), blobs))
            // File bytes alone do not bound the request: full assignment records can exceed them by megabytes.
            if (body.toByteArray().size > PACKED_HEADER_BYTES) return false
            val reply = publicationRetry(transferRemainingMs) { coordinator.json("commit-inline", body, transferRemainingMs = transferRemainingMs, encode = encodeResults) }
            return reply.statusCode() in 200..299
        }
        fun commitPacked(): Boolean {
            if (result.preparation != null || sources.size !in 1..INLINE_FILES || uniqueBytes > PACKED_BYTES) return false
            val manifest = WorkerPackedCommit(owner, result.copy(artifacts = outputs), sources.map { ResultBlob(it.key, Files.size(it.value)) })
            manifest.validate()
            val header = Json.encodeToString(manifest).toByteArray()
            require(header.size <= LARGE_RESULT_BYTES) { "result manifest exceeds the 64 MiB transport limit" }
            val path = if (header.size <= PACKED_HEADER_BYTES) "commit-packed" else "commit-packed-large"
            val reply = packedBody(header, sources).use { body ->
                publicationRetry(transferRemainingMs) { coordinator.request(path, "POST", body.publisher(), transferRemainingMs = transferRemainingMs, encoding = body.encoding) }
            }
            return reply.statusCode() in 200..299
        }
        // Encoded, raw blobs side by side compress far better than base64 strings, so an encoding worker tries packed first.
        if (!encodeResults && commitInline()) return "inline"
        if (commitPacked()) return "packed"
        if (encodeResults && commitInline()) return "inline"
        var mode = "resumable"
        if (result.preparation == null) {
            val remaining = sources.toMutableMap()
            val batch = linkedMapOf<String, Path>(); var batchBytes = 0L
            fun flushBatch(): Boolean {
                if (batch.isEmpty()) return true
                val header = Json.encodeToString(WorkerPackedArtifacts(owner,
                    batch.map { ResultBlob(it.key, Files.size(it.value)) })).toByteArray()
                require(header.size <= PACKED_HEADER_BYTES)
                val reply = packedBody(header, batch).use { packed ->
                    publicationRetry(transferRemainingMs) { coordinator.request("uploads-packed", "POST", packed.publisher(), transferRemainingMs = transferRemainingMs, encoding = packed.encoding) }
                }
                if (reply.statusCode() !in 200..299) return false // Older coordinators retain ordinary uploads.
                batch.keys.forEach { remaining.remove(it) }; batch.clear(); batchBytes = 0; mode = "packed-batches"
                return true
            }
            var supported = true
            for ((sha, file) in sources) {
                val size = Files.size(file)
                if (size > PACKED_BYTES) continue // Large individual files retain resumable range uploads.
                if (batch.size == INLINE_FILES || size > PACKED_BYTES - batchBytes) {
                    if (!flushBatch()) { supported = false; break }
                }
                batch[sha] = file; batchBytes += size
            }
            if (supported) flushBatch()
            // Deduplicate fallback requests too, including when the coordinator lacks the packed upload route.
            for ((sha, file) in remaining) uploadVerified(file, owner, sha, Files.size(file), 0, publication = true, transferRemainingMs = transferRemainingMs)
        } else {
            for ((name, file) in files) outputs[name] = upload(file, owner, transferRemainingMs = transferRemainingMs)
            return commitPreparation(owner, WorkerCommit(owner, result.copy(artifacts = outputs)), transferRemainingMs)
        }
        val body = Json.encodeToString(WorkerCommit(owner, result.copy(artifacts = outputs)))
        val bytes = body.toByteArray().size
        require(bytes <= LARGE_RESULT_BYTES) { "result manifest exceeds the 64 MiB transport limit" }
        val path = if (bytes > PACKED_HEADER_BYTES) "commit-large" else "commit"
        publicationRetry(transferRemainingMs) { coordinator.json(path, body, transferRemainingMs = transferRemainingMs, encode = encodeResults) }
        return mode
    }

    /**
     * Stream a preparation commit through zstd into a temp file without materializing large JSON strings in heap.
     * Manifests within [preparationDirectLimit] keep `/commit` for compatibility with older coordinators; larger ones
     * up to [preparationCommitLimit] upload via resumable `/uploads/{sha}` and commit via `/commit-preparation`.
     * Manifests past [preparationCommitLimit] fail terminally rather than retrying doomed preparation attempts.
     */
    @OptIn(ExperimentalSerializationApi::class)
    private fun commitPreparation(owner: AttemptOwner, commit: WorkerCommit, preparationRemaining: (() -> Long)?): String {
        Files.createDirectories(root)
        val compressed = Files.createTempFile(root, ".preparation-commit-", ".json.zst")
        try {
            var rawBytes = 0L
            val limit = preparationCommitLimit
            val ceiling = if (limit >= 1024 * 1024) "${limit / (1024 * 1024)} MiB" else "$limit B"
            RequestEncoding.encoding(Files.newOutputStream(compressed)).use { zstd ->
                val counted = object : java.io.OutputStream() {
                    private fun add(n: Int) {
                        rawBytes += n
                        if (rawBytes > limit) throw WorkerBuildFailure("preparation manifest exceeds the $ceiling transport limit")
                    }
                    override fun write(b: Int) { add(1); zstd.write(b) }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len <= 0) return
                        add(len); zstd.write(b, off, len)
                    }
                    override fun flush() = zstd.flush()
                }
                Json.encodeToStream(WorkerCommit.serializer(), commit, counted)
            }
            val compressedBytes = Files.size(compressed)
            if (rawBytes <= preparationDirectLimit) {
                if (encodeResults && compressedBytes < rawBytes) {
                    retry(transferRemainingMs = preparationRemaining) {
                        coordinator.request("commit", "POST", HttpRequest.BodyPublishers.ofFile(compressed),
                            transferRemainingMs = preparationRemaining, encoding = RequestEncoding.ZSTD)
                    }
                } else {
                    val raw = RequestEncoding.decode(Files.readAllBytes(compressed), rawBytes.toInt())
                    retry(transferRemainingMs = preparationRemaining) {
                        coordinator.request("commit", "POST", HttpRequest.BodyPublishers.ofByteArray(raw),
                            transferRemainingMs = preparationRemaining)
                    }
                }
                return "resumable"
            }
            val sha = upload(compressed, owner, transferRemainingMs = preparationRemaining)
            val ref = Json.encodeToString(WorkerArtifactCommit(owner, sha, compressedBytes, RequestEncoding.ZSTD))
            val reply = retry(transferRemainingMs = preparationRemaining) {
                coordinator.json("commit-preparation", ref, transferRemainingMs = preparationRemaining)
            }
            if (reply.statusCode() in setOf(404, 405)) {
                val mib = (rawBytes + 1024 * 1024 - 1) / (1024 * 1024)
                throw WorkerBuildFailure("preparation manifest ($mib MiB) exceeds the 64 MiB transport limit and coordinator lacks /commit-preparation")
            }
            return "artifact"
        } finally {
            Files.deleteIfExists(compressed)
        }
    }

    /** The length-prefixed [header] and the [sources]' bytes, encoded once into a file under [root] when the coordinator decodes it. */
    private fun packedBody(header: ByteArray, sources: Map<String, Path>): RequestBody {
        val prefix = java.nio.ByteBuffer.allocate(4 + header.size).putInt(header.size).put(header).array()
        return RequestEncoding.body(prefix, sources.values, root, encodeResults)
    }

    /** Keep a cloud build archive in the regional store, by content hash, instead of sending it to the coordinator. */
    private fun publishBuild(regional: BuildArchives, file: Path, trace: PreparationTrace): String {
        val verificationStarted = System.nanoTime()
        val sha = hashFile(file); val size = Files.size(file)
        val verificationMs = (System.nanoTime() - verificationStarted) / 1_000_000
        val present = retry { regional.size(sha) } == size
        if (!present) retry { regional.put(file, sha) }
        check(retry { regional.size(sha) } == size) { "regional build archive unavailable after publication" }
        trace.cache("upload", if (present) "hit" else "miss", if (present) "regional-present" else "regional-absent",
            verificationMs = verificationMs, bytes = size, checkedFiles = 1, hashedFiles = 1, hashedBytes = size)
        return sha
    }

    internal fun upload(file: Path, owner: AttemptOwner, reusable: Boolean = false, trace: PreparationTrace? = null,
                        publication: Boolean = false, transferRemainingMs: (() -> Long)? = null): String {
        val verificationStarted = System.nanoTime()
        val sha = hashFile(file); val size = Files.size(file)
        val verificationMs = (System.nanoTime() - verificationStarted) / 1_000_000
        return uploadVerified(file, owner, sha, size, verificationMs, reusable, trace, publication, transferRemainingMs)
    }
    private fun uploadVerified(file: Path, owner: AttemptOwner, sha: String, size: Long, verificationMs: Long,
                               reusable: Boolean = false, trace: PreparationTrace? = null, publication: Boolean = false,
                               transferRemainingMs: (() -> Long)? = null): String {
        var sent = false
        var resumed = false
        val reuse = if (reusable) "reuse=true&" else ""
        var offset: Long? = null
        fun <T> transfer(operation: () -> T): T =
            if (publication) publicationRetry(transferRemainingMs, operation) else retry(transferRemainingMs = transferRemainingMs, operation = operation)
        while (true) {
            val complete = transfer {
                try {
                    // Query progress only initially or after an ambiguous response; successful PUTs carry the next offset.
                    val queriedOffset = offset == null
                    val from = offset ?: Json.decodeFromString<UploadReply>(String(coordinator.request("uploads/$sha" + if (reusable) "?reuse=true" else "",
                        owner = owner, transferRemainingMs = transferRemainingMs).body())).offset
                    require(from in 0..size)
                    if (from == size && size > 0) return@transfer true
                    if (queriedOffset && from > 0) resumed = true
                    val count = minOf(size - from, 8L * 1024 * 1024).toInt()
                    val bytes = Files.newInputStream(file).use { input -> input.skipNBytes(from); input.readNBytes(count) }
                    sent = true
                    val reply = coordinator.request("uploads/$sha?${reuse}bytes=$size&offset=$from", "PUT",
                        HttpRequest.BodyPublishers.ofByteArray(bytes), owner, transferRemainingMs = transferRemainingMs)
                    val next = Json.decodeFromString<UploadReply>(String(reply.body())).offset
                    require(next in from..size && (next > from || size == 0L))
                    offset = next
                    next == size
                } catch (failure: Exception) { offset = null; throw failure }
            }
            if (complete) {
                if (reusable) trace?.cache("upload", if (sent) "miss" else "hit",
                    if (!sent) "coordinator-present" else if (resumed) "partial-upload" else "absent", verificationMs = verificationMs, bytes = size, checkedFiles = 1, hashedFiles = 1, hashedBytes = size)
                return sha
            }
        }
    }

    companion object {
        /** Longest continuous journal-pressure wait before an idle worker releases its node. */
        internal const val MAX_SOLVE_WAIT_MS = 15 * 60_000L
        /** How long a session with free slots waits before asking again for a row other sessions may have given back. */
        internal const val REFILL_POLL_MS = 15_000L
        /** Provisional output only: each upload is a coordinator write per stream, and accepted output transfers in full. */
        internal const val LIVE_LOG_INTERVAL_SEC = 5L
        /** How often the worker's console is appended to its job's files: one small coordinator write per session. */
        internal const val CONSOLE_UPLOAD_SEC = 10L

        fun main(args: List<String>): Int = runCatching {
            require(args.isEmpty()) { "worker uses allocation environment only" }
            fun env(key: String) = requireNotNull(System.getenv(key)) { "$key is required" }
            val root = Path.of(System.getenv("LAB_WORKER_ROOT") ?: env("NOMAD_TASK_DIR") + "/worker").toAbsolutePath()
            var session: WorkerSession? = null
            runCatching {
                WorkerSession(URI.create(env("LAB_WORKER_API")), env("LAB_WORKER_SESSION"), env("LAB_WORKER_TOKEN"), env("NOMAD_ALLOC_ID"),
                    Path.of(env("LAB_WORKER_IDENTITY_FILE")), env("LAB_WORKER_RELEASE"), root, Path.of(env("LAB_SUPERVISOR_SOCKET")),
                    env("LAB_WORKER_LAUNCHER"), System.getenv("LAB_WORKER_PRIVATE_TRANSPORT") == "true").also { session = it }.run()
            }.onFailure { error -> if (session?.reported !== error) printFailure(error) }.getOrThrow()
            0
        }.getOrElse { error -> workerProcessExit(generateSequence(error) { it.cause }.last()) }

        internal fun formatFailure(error: Throwable): String {
            val cause = generateSequence(error) { it.cause }.last()
            val detail = when (cause) {
                is java.nio.file.NoSuchFileException -> "missing file ${cause.file}"
                is ExecutionFenced -> "allocation fenced"
                is WorkerInfrastructureFailure -> cause.message?.take(PreparationDiagnostics.ERROR_CHARS)
                is IllegalStateException -> cause.message?.take(160)
                is kotlinx.serialization.SerializationException -> cause.message?.substringBefore("\nJSON input:")
                    ?.replace(Regex("\\s+"), " ")?.trim()?.take(160)?.ifEmpty { null } ?: "serialization error"
                is IllegalArgumentException -> cause.message
                    ?.replace(Regex("\\s+"), " ")?.trim()?.take(160)?.ifEmpty { null } ?: "invalid argument"
                else -> "session ended"
            }
            return "worker: ${cause.javaClass.simpleName}: $detail"
        }

        private fun printFailure(error: Throwable) {
            val cause = generateSequence(error) { it.cause }.last()
            System.err.println(formatFailure(error))
            // Frames identify failed runtime checks without logging manifests, environment, or credentials.
            cause.stackTrace.take(12).forEach { frame -> System.err.println("worker: at $frame") }
        }
    }
}
