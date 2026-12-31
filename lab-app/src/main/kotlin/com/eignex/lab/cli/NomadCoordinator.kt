package com.eignex.lab.cli

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.web.*
import com.eignex.lab.worker.*

import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The coordinator's parts, built in startup order as this class reads. Each maintenance loop starts as soon as the
 * parts it drives exist, so volume health stays fresh while the result journal recovers; [serve] then opens the worker
 * listener. [close] stops the listener and the loops and closes the executors and the journal, in reverse. The service
 * never calls it: it ends with its process, the listener's wait ([serve]) never returning.
 */
internal class NomadCoordinator(
    private val settings: NomadCoordinatorSettings,
    private val config: Config,
    /** Connects to Nomad ([NomadCoordinatorSettings.client]); called once, after the store and the journal are open. */
    connect: (NomadCoordinatorSettings) -> NomadControl,
) : AutoCloseable {
    private val threads = mutableListOf<Thread>()
    private val closeables = mutableListOf<AutoCloseable>()
    @Volatile private var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    /** The background threads this coordinator started, in the order it started them. */
    internal val started: List<Thread> get() = synchronized(threads) { threads.toList() }

    // Settings.
    private val cluster = settings.clusterSettings(config)
    private val queueSettings = cluster.queue
    private val nativeCapacity = nativeCapacity(config, queueSettings)

    // Volumes and the store: nothing starts on a volume that does not answer.
    private val volumeHealth = watchVolumes()
    private val heartbeats = CoordinatorHeartbeats(volumeProblem = volumeHealth::problem)
    private val store = openStore()
    private val disk = DiskGuard(volumeHealth::problem)
    init {
        loop("nomad-volume-health", 5_000) {
            volumeHealth.refresh()
            disk.allowsWork()
        }
    }

    // Results and artifacts.
    private val admissionSignal = CoordinatorSignal(minIntervalMs = WAKE_COALESCE_MS)
    private val reconcileSignal = CoordinatorSignal(minIntervalMs = WAKE_COALESCE_MS)
    private var lastBuildVolumesAtNs = Long.MIN_VALUE
    private val artifacts = closing(openResultJournal())
    init { archiveEndedJobs() }
    // Preparations on any node share task outputs through this bounded cache on the internal volume.
    private val gradleCache = config.gradleCacheBytes.takeIf { it > 0 }?.let { GradleBuildCache(config.dataDir.resolve("nomad/gradle-cache"), it) }
    init {
        loop("nomad-result-journal-status", 5_000) {
            writeResultJournalReport(config.dataDir.resolve("nomad/result-journal-status.json"), artifacts)
        }
        val fetchStaging = RegionalFetchStaging(config.dataDir.resolve("nomad/build-fetches"))
        loop("nomad-regional-fetch-staging", 60_000) {
            val removed = fetchStaging.reap()
            if (removed > 0) println("regional fetch staging: reclaimed $removed abandoned transfers")
        }
    }
    private val projections = closing(CoordinatorWork<Pair<Long, String>, Unit>("nomad-result-files", parallelism = 6, completed = reconcileSignal::wake))
    private val logWrites = closing(CoordinatorWork<Long, Unit>("nomad-job-logs"))

    // Nomad, case checks, the cluster's pools and the backend that reconciles sessions.
    private val nomad = connect(settings)
    private val caseChecks = closing(CoordinatorCaseChecks(store, CaseChecks(store, { Checkers.of(config.paths) }, ::appendSetupLog),
        ::appendSetupLog, reconcileSignal::wake))
    private val capacity = capacityCollector()
    private val hostBootstrapTokens = settings.capacity?.hostBootstrapSecretFile?.let {
        HostBootstrapTokens(Path.of(it), stateFile = config.dataDir.resolve("nomad/host-bootstrap-tokens.json"))
    }
    private val backend = backend()

    // Admission.
    // Git mirror publication stays serial; it must not block admission of already prepared experiments.
    private val admissionAsyncGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private fun admissionAsyncDone() {
        admissionAsyncGeneration.incrementAndGet()
        admissionSignal.wake()
    }
    private val sourceWork = closing(CoordinatorWork<QueueSourceKey, Pair<List<PlannedArm>, List<WorkerBundle>>>("nomad-source-publication", 1, ::admissionAsyncDone))
    private val planWork = closing(CoordinatorWork<Long, Unit>("nomad-preparation-plan", completed = ::admissionAsyncDone))
    private val sources = SourcePublication(sourceWork, TrustedQueueSources(config, artifacts, store)) { work ->
        heartbeats.track("nomad-source-publication", work)
    }
    private val queue = NomadQueue(config, store, backend, artifacts, queueSettings, disk::allowsWork,
        source = sources::poll,
        preparationPlan = { job, work -> planWork.poll(job) { heartbeats.track("nomad-preparation-plan", work) } != null },
        capacitySettings = cluster.capacity,
        capacitySnapshot = { runCatching { capacity?.snapshot() }.getOrNull() },
        asyncGeneration = admissionAsyncGeneration::get)
    private val buildVolumes = NomadBuildVolumes(nomad, queueSettings)

    // The maintenance loops.
    init {
        // Such a target still runs every job, with part of each node idle.
        cluster.memoryLimited.forEach { println("nomad queue settings: $it") }
        loop("nomad-admission", admissionSignal::await, ::admit)
        // Capacity freshness must not depend on worker reconciliation, source checks or cache maintenance.
        capacity?.let { capacity -> loop("nomad-capacity", 5_000) { capacity.collect() } }
        val cleanup = NomadAllocationCleanup(nomad, store, queueSettings)
        loop("nomad-allocation-cleanup", 300_000) { cleanup.reconcile() }
        loop("nomad-reconcile", reconcileSignal::await, ::reconcile)
        heartbeats.register("nomad-source-publication")
        heartbeats.register("nomad-preparation-plan")
        // Independent heartbeat writer: stays fresh even if admission, reconciliation or journal status wedges.
        val heartbeatsFile = config.dataDir.resolve("nomad/coordinator-heartbeats.json")
        runCatching { writeCoordinatorHeartbeats(heartbeatsFile, heartbeats) }
            .onFailure { System.err.println("nomad heartbeats: ${describeFailure(it)}") }
        val heartbeatThread = periodic("nomad-heartbeats", 5_000) { writeCoordinatorHeartbeats(heartbeatsFile, heartbeats) }
        synchronized(threads) { threads += heartbeatThread }
    }

    /** Serve the worker protocol, and the capacity API when capacity is integrated; with [wait], until the server stops. */
    fun serve(wait: Boolean) {
        val server = embeddedServer(Netty, configure = { workerListeners(settings) }) {
            workerApi(store, backend, artifacts, gradleCache = gradleCache, workAllowed = disk::allowsWork, bootstrapTokens = hostBootstrapTokens)
            capacity?.let { capacityApi(it, bootstrapTokens = hostBootstrapTokens, journal = artifacts::status) }
        }
        this.server = server
        server.start(wait = wait)
    }

    /** Stop the listener, then the loops, then the executors and the journal: the reverse of their start. */
    override fun close() {
        server?.stop(0, 1_000)
        started.asReversed().forEach(::stop)
        synchronized(closeables) { closeables.toList() }.asReversed().forEach { runCatching { it.close() } }
    }

    private fun watchVolumes(): VolumeHealth {
        synchronized(threads) { threads += Volumes.watch(config.paths) }
        val missing = Volumes.missing(config.paths)
        val broken = Volumes.report(config.paths, includeArchives = false).firstNotNullOfOrNull { it.problem }
        require(missing == null && broken == null) { "coordinator volumes unavailable: ${missing ?: broken}" }
        for (entry in Volumes.archivePaths(config.paths)) {
            val mount = VolumeProbes.mountPointOf(Path.of(entry.path), config.paths.volumesRoot)
            if (mount != null && !VolumeProbes.isMounted(mount)) {
                System.err.println("archive volume unavailable (hot work unaffected): ${entry.label} volume $mount is not mounted")
            }
        }
        // Start even when free space is below minFreeBytes so archivers and heartbeats stay alive to recover disk space;
        // disk.allowsWork() still holds admission, journal writes and capacity collection until free space recovers.
        val health = VolumeHealth(reason = { Volumes.hold(config.paths, config.minFreeBytes) })
        health.refresh()
        return health
    }

    private fun openStore(): Store {
        Files.createDirectories(config.dataDir)
        return Store(config.database)
    }

    /**
     * The result journal over the hot artifact store. Actual writes retain synchronous mount/free-space validation, on
     * the background/IO workers only. Cloud preparations leave their build archives in the regional store, and cloud
     * solves their large outputs; this machine fetches one only to read it.
     */
    private fun openResultJournal(): ResultJournal {
        val journalRoot = config.dataDir.resolve("nomad/result-journal")
        Files.createDirectories(journalRoot.parent)
        FileChannel.open(config.dataDir, StandardOpenOption.READ).use { it.force(true) }
        val localArtifacts = LocalArtifactStore(config.dataDir.resolve("nomad/artifacts"), writable = { Volumes.hold(config.paths, config.minFreeBytes) == null })
        return ResultJournal(journalRoot,
            BuildArchives.coordinator()?.let { RegionalArtifactStore(localArtifacts, it, config.dataDir.resolve("nomad/build-fetches"), ResultBlobs.coordinator()) } ?: localArtifacts,
            maxBytes = config.resultJournalBytes,
            writable = { Files.getFileStore(journalRoot).usableSpace >= config.minFreeBytes },
            solveAdmissionChanged = { admissionSignal.wake(); reconcileSignal.wake() })
    }

    /** Ended jobs' artifacts and directories leave the internal SSD for the archive volumes; active jobs stay hot. */
    private fun archiveEndedJobs() {
        val storage = JobStorage(config.paths, store)
        // Serialize artifact and job-directory archiving with a fair lock acquired per job so neither loop starves the
        // other while still preventing competing bulk writes and full-volume flushes against the same spinning disk.
        val archiveLock = java.util.concurrent.locks.ReentrantLock(true)
        fun withArchiveLock(block: () -> Boolean): Boolean {
            archiveLock.lockInterruptibly()
            return try { block() } finally { archiveLock.unlock() }
        }
        fun archiveStep(label: String, archive: Path, batch: Int, lastProblem: () -> String?, setProblem: (String?) -> Unit, oneJob: () -> Boolean): Int {
            var archivedCount = 0
            repeat(batch) {
                if (Thread.currentThread().isInterrupted) return archivedCount
                val moved = withArchiveLock {
                    val problem = Volumes.archiveProblem(config.paths, label, archive, config.minFreeBytes)
                    if (problem != null) {
                        if (problem != lastProblem()) System.err.println("$label paused: $problem")
                        setProblem(problem)
                        false
                    } else {
                        if (lastProblem() != null) System.err.println("$label resumed")
                        setProblem(null)
                        oneJob()
                    }
                }
                if (!moved) return archivedCount
                archivedCount++
            }
            return archivedCount
        }
        fun nextArchiveDelay(urgent: Boolean, archived: Int, batch: Int): Long = when {
            urgent && archived >= batch -> 1_000L
            urgent && archived > 0 -> 15_000L
            urgent -> 60_000L
            archived >= batch -> 5_000L
            else -> 300_000L
        }
        config.artifactArchive?.let { archive ->
            val archiver = ArtifactArchiver(config.dataDir.resolve("nomad/artifacts"), archive, store::ended, artifacts::pending, config.artifactArchiveGraceMs,
                urgent = { freeBytes(config.dataDir) < config.hotTargetFreeBytes }, storage = storage)
            if (MacRenameSwap.supported) {
                var nextWaitMs = 300_000L
                var lastProblem: String? = null
                loop("nomad-artifact-archive", { Thread.sleep(nextWaitMs) }) {
                    val urgentBefore = Files.isDirectory(config.dataDir) && freeBytes(config.dataDir) < config.hotTargetFreeBytes
                    val batch = if (urgentBefore) 16 else 8
                    val archived = archiveStep("artifact archive", archive, batch, { lastProblem }, { lastProblem = it }) {
                        archiver.pass(limit = 1).isNotEmpty()
                    }
                    val urgent = Files.isDirectory(config.dataDir) && freeBytes(config.dataDir) < config.hotTargetFreeBytes
                    nextWaitMs = nextArchiveDelay(urgent, archived, batch)
                }
            } else System.err.println("artifact archive: atomic rename swap unsupported on this host; archiving off")
        }
        config.jobsArchive?.let { archive ->
            // Short-lived cache for candidate filtering; skipPreparedTrees rechecks live DB state under the job lock.
            var protectedAt = 0L
            var protectedSnapshot = emptySet<Long>()
            fun protectedForFilter(): Set<Long> {
                val at = now()
                if (at - protectedAt >= 5_000L) {
                    protectedSnapshot = store.holds.active().mapTo(HashSet()) { it.job } +
                        store.executionMaintenance.replayProtectedJobIds()
                    protectedAt = at
                }
                return protectedSnapshot
            }
            fun activeHolds(): Set<Long> = store.holds.active().mapTo(HashSet()) { it.job }
            fun hasHotPreparedTrees(job: Long): Boolean =
                Files.isDirectory(config.jobsDir.resolve("$job/${JobFileNames.PREPARED_TREES}"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
            // Keep replay-protected or held DONE jobs' native prepared-trees on SSD (zero-byte APFS clones of
            // worker-cache/builds) rather than copying thousands of files onto the spinning archive volume. Once no
            // longer protected, omit prepared-trees when archiving so they never touch the spinning disk.
            fun deferHotPrepared(job: Long): Boolean =
                hasHotPreparedTrees(job) && job in protectedForFilter() && store.jobStatus(job) == Status.DONE
            fun skipPreparedTrees(job: Long): Boolean =
                store.jobStatus(job) == Status.DONE && job !in activeHolds() && job !in store.executionMaintenance.replayProtectedJobIds()
            fun redundantJobFiles(job: Long): Set<String> {
                val accepted = store.execution.acceptedArtifacts(job)
                if (accepted.isEmpty()) return emptySet()
                val work = store.jobHeader(job)?.experiment?.work
                val candidates = accepted.filterKeys { name ->
                    !NomadBackend.shouldProject(work, name) &&
                        runCatching { !JobTrim.keeps(safeRelative(name)) }.getOrDefault(true)
                }
                if (candidates.isEmpty()) return emptySet()
                val distinctHashes = candidates.values.toSet()
                val present = artifacts.sizes(job, distinctHashes).keys
                val regional = if (present.size < distinctHashes.size) store.execution.acceptedRegionalBlobs(job).keys else emptySet()
                return candidates.filterValues { it in present || it in regional }.keys
            }
            // The same grace as artifacts.
            val archiver = JobDirArchiver(config.jobsDir, archive, store::ended, config.artifactArchiveGraceMs,
                urgent = { freeBytes(config.jobsDir) < config.hotTargetFreeBytes }, storage = storage,
                defer = ::deferHotPrepared, skipPreparedTrees = ::skipPreparedTrees, redundantFiles = ::redundantJobFiles)
            var nextWaitMs = 300_000L
            var lastProblem: String? = null
            loop("nomad-job-archive", { Thread.sleep(nextWaitMs) }) {
                val urgentBefore = Files.isDirectory(config.jobsDir) && freeBytes(config.jobsDir) < config.hotTargetFreeBytes
                val batch = if (urgentBefore) 16 else 8
                val archived = archiveStep("job archive", archive, batch, { lastProblem }, { lastProblem = it }) {
                    Files.isDirectory(config.jobsDir) && archiver.pass(limit = 1).isNotEmpty()
                }
                val urgent = Files.isDirectory(config.jobsDir) && freeBytes(config.jobsDir) < config.hotTargetFreeBytes
                nextWaitMs = nextArchiveDelay(urgent, archived, batch)
            }
        }
    }

    /** Appends [line] to job [job]'s setup log. */
    private fun appendSetupLog(job: Long, line: String) = config.createJobDir(job).resolve("setup.log").toFile().appendText("$line\n")

    private fun capacityCollector(): CapacityCollector? = settings.capacity?.let { integration ->
        CapacityCollector(checkNotNull(cluster.capacity), integration.inventoryFiles.map(Path::of),
            Path.of(integration.healthTokenFile), config.dataDir.resolve("nomad/capacity-state.json"), store, nomad, disk::allowsWork, config.localNodeTags,
            scalerRestartFile = integration.scalerRestartFile?.let(Path::of))
    }

    private fun backend(): NomadBackend {
        val snapshot = { runCatching { capacity?.snapshot() }.getOrNull() }
        val spotFallback = NomadSpotFallback(cluster, snapshot,
            { store.jobHeader(it)?.experiment }, store.execution::preparationInterruptions)
        val billingAffinity = NomadBillingAffinity(snapshot)
        val placedPending = java.util.concurrent.atomic.AtomicReference<Set<String>>(emptySet())
        val cloudPriority = CloudPriority(store, queueSettings.targets,
            cluster.capacity?.pools?.mapTo(hashSetOf()) { it.nodeClass },
            yieldGraceMs = CLOUD_YIELD_GRACE_MS, cacheMs = CLOUD_YIELD_CACHE_MS,
            isPlaced = { it in placedPending.get() })
        return NomadBackend(store, nomad, artifacts, config::createJobDir, disk::allowsWork,
            pendingPlacement = { job, budget -> billingAffinity.apply(spotFallback.apply(job, budget)) },
            changed = { admissionSignal.wake(); reconcileSignal.wake() }, solveAllowed = artifacts::allowsNewSolve,
            projectResult = { job, iteration, work -> projections.poll(job to iteration, work) != null },
            writeLog = { job, work -> logWrites.submit(job, work) }, checkCase = caseChecks::check,
            placementPolicy = NomadPlacementPolicy(queueSettings)::apply, workerRuntime = NomadWorkerRuntime(queueSettings)::replace,
            nativeMayClaim = { _ -> !Files.exists(config.nativeYield) }, nativeCapacity = nativeCapacity,
            nativeBuildCores = config.buildCores,
            admit = { manifest, template ->
                val cores = if (manifest.preparationTimeoutSec != null) config.nativePreparationCores else config.cores
                Placement.admit(cluster, manifest, template, cores, config.maxParallel)
            },
            nativeNodeTags = queueSettings.targets.firstOrNull { it.native }?.capabilities ?: config.localNodeTags,
            nativeHeadroomCores = queueSettings.nativeHeadroomCores,
            confirmationHeadroomCores = queueSettings.confirmationHeadroomCores,
            cloudPriority = cloudPriority::allows,
            cloudMayClaim = cloudPriority::allowsRow,
            onPlacedPending = placedPending::set,
            nativeMaxParallel = config.maxParallel, maxVcpusPerJob = queueSettings.maxVcpusPerJob,
            perHostParallel = queueSettings.perHostParallel, maxSessionsPerJob = queueSettings.maxSessionsPerJob,
            nativeCaseMemoryMiB = queueSettings.caseMemoryMiB, nativeSessionMemoryMiB = queueSettings.sessionMemoryMiB,
            queueSettings = queueSettings, wakeReconcile = reconcileSignal::wake)
    }

    /** One admission pass: reconcile the queue, then forget background work of jobs that no longer need it. */
    private fun admit() {
        queue.reconcile()
        val active = store.activeJobs()
        sources.retain(active)
        planWork.retain(active.filter { !it.setupDone }.map { it.id }.toSet())
    }

    /** One reconciliation pass over the workers' sessions, then the build cache volumes (throttled), whose failure is only logged. */
    private fun reconcile() {
        backend.reconcile()
        val nowNs = System.nanoTime()
        if (lastBuildVolumesAtNs == Long.MIN_VALUE || nowNs - lastBuildVolumesAtNs >= BUILD_VOLUMES_INTERVAL_NS) {
            lastBuildVolumesAtNs = nowNs
            runCatching { buildVolumes.reconcile() }.onFailure { System.err.println("nomad build cache: ${describeFailure(it)}") }
        }
    }

    private fun loop(name: String, everyMs: Long, work: () -> Unit) = loop(name, { Thread.sleep(everyMs) }, work)

    private fun loop(name: String, wait: () -> Unit, work: () -> Unit) {
        heartbeats.register(name)
        val thread = periodic(name, wait) { heartbeats.track(name, work) }
        synchronized(threads) { threads += thread }
    }

    private fun <T : AutoCloseable> closing(closeable: T): T = closeable.also { synchronized(closeables) { closeables += it } }

    /** Interrupt [thread] until it ends: a round that swallows one interrupt meets the next. */
    private fun stop(thread: Thread) {
        val deadline = System.nanoTime() + STOP_TIMEOUT_NS
        while (thread.isAlive && System.nanoTime() < deadline) {
            thread.interrupt()
            thread.join(100)
        }
    }

    private companion object {
        const val STOP_TIMEOUT_NS = 10_000_000_000L
        const val CLOUD_YIELD_GRACE_MS = 15_000L
        const val CLOUD_YIELD_CACHE_MS = 2_000L
        const val WAKE_COALESCE_MS = 250L
        const val BUILD_VOLUMES_INTERVAL_NS = 60_000_000_000L
    }
}

/**
 * Each admitted job's sources, published on one serial worker so that admission never waits on a Git mirror: a job's
 * publication is polled each pass until it is done, and one for inputs the job no longer has is dropped.
 */
internal class SourcePublication(
    private val work: CoordinatorWork<QueueSourceKey, Pair<List<PlannedArm>, List<WorkerBundle>>>,
    private val sources: TrustedQueueSources,
    private val runPublish: (() -> Pair<List<PlannedArm>, List<WorkerBundle>>) -> Pair<List<PlannedArm>, List<WorkerBundle>> = { it() },
) {
    /** [job]'s published sources for [targets] under [settings], or null while their publication runs. */
    fun poll(job: Job, targets: List<NomadQueueTarget>, settings: NomadQueueSettings): Pair<List<PlannedArm>, List<WorkerBundle>>? {
        val key = QueueSourceKey(job.id, checkNotNull(job.experiment), targets, settings)
        work.retainWhere { it.job != job.id || it == key }
        return work.poll(key) { runPublish { sources.publish(job, targets, settings) } }
    }

    /** Keep only publications of [active] jobs that are neither paused nor cancelled, for the experiment each has now. */
    fun retain(active: List<Job>) {
        val jobs = active.filter { !it.paused && !it.cancelRequested }.associateBy { it.id }
        work.retainWhere { key -> jobs[key.job]?.experiment == key.experiment }
    }
}

/** What the Mac's native worker may hold: all of this machine's cores and the smallest native target's memory, if any. */
internal fun nativeCapacity(config: Config, queue: NomadQueueSettings): ResourceBudget? =
    queue.targets.filter { it.native }.minOfOrNull { it.template.budget.memoryMiB }?.let { ResourceBudget(config.cores * 1000, it) }

/** The worker listener: its address, and the private interface's beside it when set; 30-second request and response timeouts. */
internal fun NettyApplicationEngine.Configuration.workerListeners(settings: NomadCoordinatorSettings) {
    connectors.add(EngineConnectorBuilder().apply { host = settings.bindAddress; port = settings.workerPort })
    settings.privateBindAddress?.let { address -> connectors.add(EngineConnectorBuilder().apply { host = address; port = settings.workerPort }) }
    requestReadTimeoutSeconds = 30; responseWriteTimeoutSeconds = 30
}
