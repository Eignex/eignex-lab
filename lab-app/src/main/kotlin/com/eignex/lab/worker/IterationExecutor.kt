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

import com.eignex.lab.bench.BenchInputRoot
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** Runs only coordinator-approved domain work. No Store, provider client, source resolution or capacity credentials. */
internal class IterationExecutor(
    private val supervisor: ProcessSupervisor, private val cache: VerifiedCache,
    private val bundleInput: (WorkerBundle, PreparationTrace) -> java.io.InputStream,
    private val launcher: String, private val os: String, private val arch: String,
    private val buildCache: WorkerBuildCache? = null,
    private val inputCache: WorkerInputCache? = null,
    private val privateWorkspaces: WorkerWorkspaces? = null,
    private val nativeTrees: NativePreparedTrees? = NativePreparedTrees.environment(),
) {
    fun run(manifest: WorkManifest, indices: List<Int>, directory: Path, host: String, generation: Int,
            prepared: () -> Unit = {}, starting: (WorkCase) -> Unit = {}, remainingRunMs: () -> Long? = { null },
            trace: PreparationTrace = PreparationTrace(),
            attemptInput: (WorkerBundle, PreparationTrace) -> java.io.InputStream = bundleInput,
            inputSignature: ((InputSignature) -> SignedInput)? = null,
            sessionCpu: Semaphore? = null,
            remainingLeaseMs: () -> Long): IterationResult {
        val runLimit = remainingRunMs() ?: Experiments.runTimeoutSec(manifest.experiment)?.times(1000)
        val runDeadline = runLimit?.let { System.nanoTime() + it.coerceAtLeast(0) * 1_000_000 }
        fun runRemaining() = runDeadline?.let { minOf((it - System.nanoTime()) / 1_000_000, remainingRunMs() ?: Long.MAX_VALUE) }
        fun checkRun() {
            if (runRemaining()?.let { it <= 0 } == true) throw RunDeadlineExceeded()
            if (remainingLeaseMs() <= 0) throw ExecutionFenced("lease expired during staging")
        }
        checkRun()
        val timer = AdapterResources.timer(os)
        require(manifest.experiment.work.bench?.adapterResources != true || timer != null) {
            "adapter resources require GNU time on this worker: install Homebrew's gnu-time (gtime)"
        }
        require(indices.isNotEmpty() && indices.distinct().size == indices.size)
        val selected = indices.map { index -> manifest.cases.single { it.index == index } }
        // A claim holds whole paired rows: one, or several when the session runs more cases at once than a row has arms.
        val rows = selected.map { Triple(it.problem, it.seed, it.repeat) }.toSet()
        val expected = manifest.cases.filter { Triple(it.problem, it.seed, it.repeat) in rows }
        require(expected.map { it.index }.toSet() == indices.toSet()) { "partial paired iteration" }
        Files.createDirectories(directory)
        val stagingStart = System.nanoTime()
        val inputs = trace.step("inputs") {
            if (manifest.sharedInputs.isNotEmpty()) {
                requireNotNull(SharedInputs.environment(publishSignature = inputSignature)) { "shared input transport is not configured" }
                    .acquire(manifest.sharedInputs, ::checkRun, required = iterationInputPaths(selected))
            } else null
        }
        val neededSourcePaths = iterationSourcePaths(selected)
        val matchedSharedSources = manifest.sharedSourceInputs.filter { input ->
            neededSourcePaths.any { input.file.path == it || input.file.path.startsWith(it.trimEnd('/') + "/") }
        }
        val matchedBundledSources = manifest.sourceInputs?.files.orEmpty().filter { file ->
            neededSourcePaths.any { file.path == it || file.path.startsWith(it.trimEnd('/') + "/") }
        }
        var sourceLease: SharedInputLease? = null
        var slotStaging: WorkerSlotStaging? = null
        var heldSlots: Map<String, List<WorkerSlotStaging.Slot>> = emptyMap()
        try {
        sourceLease = trace.step("inputs") {
            if (matchedSharedSources.isNotEmpty()) {
                requireNotNull(SharedInputs.environment(publishSignature = inputSignature)) { "shared input transport is not configured" }
                    .acquire(manifest.sharedSourceInputs, ::checkRun, required = neededSourcePaths)
            } else null
        }
        val stagedSourceDir = if (manifest.sourceInputs != null && matchedBundledSources.isNotEmpty()) {
            directory.resolve("staged-source-inputs").also { dir ->
                withInput(manifest.sourceInputs, ::checkRun, trace, attemptInput) { input -> copyTree(input, dir, ::checkRun) }
            }
        } else null
        val sourceOverlay: List<Pair<String, Path>> = when {
            sourceLease != null -> matchedSharedSources
                .map { it.file.path to sourceLease.directory.resolve(safeRelative(it.file.path)) }
                .sortedBy { it.first }
            stagedSourceDir != null -> matchedBundledSources
                .map { it.path to stagedSourceDir.resolve(safeRelative(it.path)) }
                .sortedBy { it.first }
            else -> emptyList()
        }
        val sourceOverlayKey = when {
            sourceOverlay.isEmpty() -> ""
            sourceLease != null -> "\nsourceInputs=" + matchedSharedSources
                .sortedBy { it.file.path }
                .joinToString("\n") { "${it.file.path}:${it.file.sha256}" }
            else -> "\nsourceInputs=" + matchedBundledSources
                .sortedBy { it.path }
                .joinToString("\n") { "${it.path}:${it.sha256}" }
        }
        val corpus = inputs?.directory ?: directory.resolve("corpus")
        if (manifest.inputCorpus != null) {
            withInput(manifest.inputCorpus, ::checkRun, trace, attemptInput) { input -> copyTree(input, corpus, ::checkRun) }
        } else Files.createDirectories(corpus)
        val inputsReady = System.nanoTime()
        val rowGroups = selected.groupBy { Triple(it.problem, it.seed, it.repeat) }.values.toList()
        val simultaneous = manifest.experiment.simultaneousArms
        val concurrent = minOf(manifest.budget.parallel, if (simultaneous) selected.size else rowGroups.size).coerceAtLeast(1)
        // Cases running at once each get their own copy of their commit's tree: a consumer's case may build in it (a
        // koblas vendor comparison runs Gradle there), and builds sharing one tree corrupt each other. Slot 0 keeps the
        // tree's existing key, so a serial session is unchanged. Attempts running at once in one session take distinct
        // slot numbers ([slotNumbers]), so they never share a tree either.
        val shaDemand = if (simultaneous) selected.groupingBy { manifest.arms[it.arm].sha }.eachCount()
        else rowGroups.flatMap { row -> row.map { manifest.arms[it.arm].sha }.distinct() }.groupingBy { it }.eachCount()
        val groups = shaDemand.mapValues { (sha, count) ->
            val bundle = manifest.bundles.single { it.commit == sha && it.os == os && it.arch == arch }
            val base = ExecutionStore.digest(kotlinx.serialization.json.Json.encodeToString(WorkerBundle.serializer(), bundle))
            slotNumbers.acquire(sha, minOf(count, concurrent)).map { slot ->
                val key = if (slot == 0) base else ExecutionStore.digest("$base\nslot=$slot")
                WorkerSlotStaging.Slot(sha, key, slot)
            }
        }
        heldSlots = groups
        val slots = groups.values.flatten()
        val staging = WorkerSlotStaging(manifest.budget, slots.size, ::checkRun).also { slotStaging = it }
        val staged = trace.step("workspace") {
            staging.stage(slots,
                reuse = { slot, check -> privateWorkspaces?.reuse(slot.key, sourceOverlayKey, check) },
                source = { sha, check, consume ->
                    val bundle = manifest.bundles.single { it.commit == sha && it.os == os && it.arch == arch }
                    val local = if (bundle.tree == null) null else nativeTrees
                    if (local != null) local.use(bundle, check) { source, _ -> consume(source) }
                    else withInput(bundle, check, trace, attemptInput) { source ->
                        fun stageWorkspace(tree: Path) = trace.step("workspace") { consume(tree) }
                        if (bundle.build == null) stageWorkspace(source) else requireNotNull(buildCache) { "source build cache is not configured" }
                            .withPreparedSource(bundle, manifest.budget, environment(), ::runRemaining, remainingLeaseMs, trace,
                                source = { consumeSource -> consumeSource(source) },
                                declaredWorkspace = bundle.build.benchManifest != null,
                                distributionStore = SharedInputs.environment(publishSignature = inputSignature)?.asDistributionStore(),
                                use = ::stageWorkspace)
                    }
                },
                copy = { slot, source, check ->
                    privateWorkspaces?.copySealed(slot.key, source, sourceOverlay, sourceOverlayKey, check)
                        ?: directory.resolve("worktrees").resolve(if (slot.number == 0) slot.source else "${slot.source}-${slot.number}")
                            .also { dest -> copyTree(source, dest, check); applySourceOverlay(dest, sourceOverlay, check) }
                })
        }
        staging.finish()
        val worktrees = groups.mapValues { (_, group) ->
            java.util.concurrent.ArrayBlockingQueue<Path>(group.size).also { pool ->
                group.forEach { slot -> pool.add(staged.paths.getValue(slot.key)) }
            }
        }
        val workspacesReady = System.nanoTime()
        // Fresh private execution copies are already sealed before their paths are exposed to consumers.
        trace.ready()
        prepared()
        println("worker staging timing: inputsMs=${(inputsReady-stagingStart)/1_000_000} workspaceMs=${(workspacesReady-inputsReady)/1_000_000} setupMs=0 sealMs=0 notifyMs=${(System.nanoTime()-workspacesReady)/1_000_000} fresh=${staged.fresh}")
        val timedOut = java.util.concurrent.atomic.AtomicBoolean()
        val cpu = sessionCpu ?: Semaphore(manifest.budget.cpuMillis, true)
        val rowGates = if (manifest.experiment.simultaneousArms) {
            selected.groupBy { Triple(it.problem, it.seed, it.repeat) }.mapNotNull { (rowKey, rowCases) ->
                if (rowCases.size <= 1 || concurrent < rowCases.size) return@mapNotNull null
                val rowPermits = rowCases.sumOf { case ->
                    val arm = manifest.arms[case.arm].arm
                    val benchCase = case.executionCase ?: case.problem.benchCase
                    Math.multiplyExact(benchCase?.resources?.cpus ?: arm.cores, 1000)
                }
                if (rowPermits > manifest.budget.cpuMillis) return@mapNotNull null
                rowKey to RowStartGate(rowCases.size)
            }.toMap()
        } else emptyMap()
        val threads = Executors.newFixedThreadPool(concurrent)
        fun runCase(case: WorkCase): ExecutionCaseResult {
            val arm = manifest.arms[case.arm].arm
            val benchCase = case.executionCase ?: case.problem.benchCase
            val reference = arm.values["backend"] == REFERENCE_BACKEND
            val permits = Math.multiplyExact(benchCase?.resources?.cpus ?: arm.cores, 1000)
            require(permits <= manifest.budget.cpuMillis) { "bench case exceeds the session CPU budget" }
            val rowGate = rowGates[Triple(case.problem, case.seed, case.repeat)]
            var gated = false
            var acquiredCpu = false
            val trees = worktrees.getValue(manifest.arms[case.arm].sha)
            var worktree: Path? = null
            try {
                while (!cpu.tryAcquire(permits, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    checkRun()
                    if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("execution interrupted")
                }
                acquiredCpu = true
                val takenTree = trees.take()
                worktree = takenTree
                checkRun()
                check(remainingLeaseMs() > 0) { "lease expired before starting case" }
                starting(case)
                val problem = case.problem.copy(model = case.problem.model?.let { portablePath(it, takenTree, corpus).toString() },
                    data = case.problem.data?.let { portablePath(it, takenTree, corpus).toString() },
                    includeDirs = case.problem.includeDirs.map { portablePath(it, takenTree, corpus).toString() })
                val unusable = benchCase?.let { bench ->
                    try { BenchRuns.validateInputs(bench, takenTree, corpus, sharedCorpus = inputs != null); null }
                    catch (failure: IllegalArgumentException) { BenchRuns.inputFailure(bench, failure) }
                }
                if (unusable != null) {
                    val at = now()
                    Files.writeString(directory.resolve("${case.index}.exit"), "${unusable.exit}\n")
                    return ExecutionCaseResult(case.index, unusable.exit, at, at, unusable.json.takeIf { !reference })
                }
                val command = if (reference) Experiments.referenceCommand(launcher, problem, arm, case.seed, case.index)
                    else when (val work = manifest.experiment.work) {
                        is Work.Bench -> {
                            BenchRuns.writeCase(directory, case.index, requireNotNull(benchCase))
                            BenchRuns.command(takenTree, work.spec, case.index, corpus, manifest.experiment.repository,
                                timer ?: AdapterResources.TIMER)
                        }
                        is Work.Profile -> ProfileRuns.command(takenTree.toString(), manifest.experiment.repository, work.main, case.index, corpus.toString(), arm.debug)
                        is Work.Analysis, is Work.Script, Work.Recipe -> error("execution requires a repository bench manifest or explicit profile")
                    }
                // Keep solver and adapter scratch caches isolated per case and outside cases/<n> so they are never uploaded as artifacts.
                val caseCache = directory.resolve("case-caches/${case.index}")
                val benchCache = caseCache.resolve("bench")
                val xdgCache = caseCache.resolve("xdg")
                Files.createDirectories(benchCache)
                Files.createDirectories(xdgCache)
                val env = environment() + mapOf(
                    "JOB_DIR" to directory.toString(),
                    "LAB_WORKSPACE_CACHE" to benchCache.toString(),
                    "XDG_CACHE_HOME" to xdgCache.toString(),
                )
                val adapterResources = manifest.experiment.work.bench?.adapterResources == true && !reference
                val timerSha = if (adapterResources) runCatching { hashFile(Path.of(checkNotNull(timer))) }.getOrNull() else null
                // Synchronize simultaneous arms before starting the case clock, deadline, or native-startup capture.
                if (rowGate != null) {
                    gated = true
                    rowGate.arriveAndAwait(::checkRun)
                }
                val start = now()
                val processRunMs = runRemaining()
                val graceMs = minOf(Experiments.STOP_GRACE_SEC * 1000, processRunMs?.let { (it / 10).coerceAtLeast(0) } ?: Long.MAX_VALUE)
                val caseDeadline = System.nanoTime() + case.timeoutSec * 1_000_000_000
                val capture = if (manifest.experiment.measurement == Measurement.NATIVE_STARTUP) {
                    NativeStartupCapture(listOf("bash", "-c", command), takenTree,
                        directory.resolve("cases/${case.index}/native-startup"), directory,
                        NativeStartupCapture.Binding(manifest.session, case.index, generation, host, manifest.arms[case.arm].sha),
                        supervisor, { minOf((caseDeadline - System.nanoTime()) / 1_000_000,
                            runRemaining() ?: Long.MAX_VALUE, remainingLeaseMs()).coerceAtLeast(0) }, os == "mac")
                } else null
                // Its peak resident memory, which the supervisor reads only after it has ended: nothing runs beside it to measure.
                var peak: Long? = null
                var exit = try { capture.use {
                    val timeout = if (it == null) case.timeoutSec else NativeStartupCapture.remainingCaseSeconds(caseDeadline, System.nanoTime())
                    if (timeout == 0L) {
                        Termination.record(directory.resolve("${case.index}.termination"), "timeout: native diagnostic setup exhausted the case allowance")
                        124
                    } else supervisor.run(it?.argv ?: listOf("bash", "-c", command), takenTree, env,
                        directory.resolve("${case.index}.out"), directory.resolve("${case.index}.err"), timeout,
                        graceMs = graceMs, runRemainingMs = runRemaining(), observeTermination = { ended -> peak = ended.maxRssKiB },
                        remainingLeaseMs = remainingLeaseMs)
                }
                } catch (_: RunDeadlineExceeded) {
                    timedOut.set(true)
                    Termination.record(directory.resolve("${case.index}.termination"), Termination.deadline(graceMs))
                    124
                }
                if (exit == 124 && !Files.exists(directory.resolve("${case.index}.termination"))) {
                    Termination.record(
                        directory.resolve("${case.index}.termination"),
                        "timeout: case exceeded ${case.timeoutSec} s limit, so the supervisor sent SIGTERM and SIGKILL after ${msText(graceMs)}",
                    )
                }
                val finish = now()
                if (adapterResources) AdapterResources.capture(directory, case.index, command, exit, timerSha)
                val record = if (manifest.experiment.isBench && !reference) {
                    val resultFile = directory.resolve("cases/${case.index}/out/result.json")
                    val processed = BenchRuns.executionRecord(
                        resultFile.takeIf(Files::isRegularFile)?.let(Files::readString), requireNotNull(benchCase), exit)
                    exit = processed.exit
                    processed.json
                } else directory.resolve("cases/${case.index}").toFile().listFiles { f -> f.extension == "json" }?.singleOrNull()?.readText()
                Files.writeString(directory.resolve("${case.index}.exit"), "$exit\n")
                return ExecutionCaseResult(case.index, exit, start, finish, record, recordedCommand(directory, case.index, command), maxRssKiB = peak)
            } finally {
                if (!gated) rowGate?.arriveAndSkip()
                worktree?.let(trees::put)
                if (acquiredCpu) cpu.release(permits)
            }
        }
        try {
            // Unless simultaneousArms is enabled, serialize arms within each paired row while running distinct rows concurrently.
            val tasks: List<Callable<List<ExecutionCaseResult>>> = if (simultaneous) {
                selected.map { case -> Callable { listOf(runCase(case)) } }
            } else {
                rowGroups.map { rowCases -> Callable { rowCases.map(::runCase) } }
            }
            val results = threads.invokeAll(tasks).flatMap { future ->
                try { future.get() } catch (error: java.util.concurrent.ExecutionException) {
                    // The session handles these by type; other failures stay wrapped as before.
                    val cause = error.cause
                    if (cause is RunDeadlineExceeded || cause is ExecutionFenced || cause is LeaseLost) throw cause
                    throw error
                }
            }
            return IterationResult(results, runTimedOut = timedOut.get())
        } finally { threads.shutdownNow() }
        } finally { try { inputs?.close() } finally { try { sourceLease?.close() } finally { try { slotStaging?.close() } finally {
            heldSlots.forEach { (sha, slots) -> slotNumbers.release(sha, slots.map { it.number }) }
        } } } }
    }

    /** Synchronizes simultaneous arms of a paired row before process launch while staying cancellable on lease/run expiry or sibling failure. */
    internal class RowStartGate(parties: Int) {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val ready = lock.newCondition()
        private var pending = parties
        private var released = parties <= 1

        fun arriveAndSkip() {
            lock.lock()
            try {
                if (pending > 0) pending--
                if (pending == 0) {
                    released = true
                    ready.signalAll()
                }
            } finally {
                lock.unlock()
            }
        }

        fun arriveAndAwait(checkActive: () -> Unit) {
            lock.lock()
            try {
                if (pending > 0) pending--
                if (pending == 0) {
                    released = true
                    ready.signalAll()
                    return
                }
                while (!released) {
                    checkActive()
                    if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("simultaneous start interrupted")
                    ready.await(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            } finally {
                lock.unlock()
            }
        }
    }

    private val slotNumbers = SlotNumbers()

    /** The private workspace slots each commit's cases use in this session now: an attempt takes the lowest free ones. */
    internal class SlotNumbers {
        private val used = mutableMapOf<String, MutableSet<Int>>()
        fun acquire(sha: String, count: Int): List<Int> = synchronized(used) {
            val taken = used.getOrPut(sha) { mutableSetOf() }
            generateSequence(0) { it + 1 }.filter { it !in taken }.take(count).toList().also { taken.addAll(it) }
        }
        fun release(sha: String, numbers: List<Int>) = synchronized(used) {
            used[sha]?.let { taken -> taken.removeAll(numbers.toSet()); if (taken.isEmpty()) used.remove(sha) }
        }
    }

    /** Large literal arguments stay intact in the invocation and artifact; bounded result metadata uses the planned command. */
    internal fun recordedCommand(directory: Path, index: Int, command: String): String? {
        if (command.length <= 65536) return command
        val file = directory.resolve("cases/$index/command.sh")
        Files.createDirectories(file.parent)
        Files.writeString(file, command + "\n")
        return null
    }

    private fun environment(): Map<String, String> = workerExecutionEnvironment(os == "mac")
    private fun <T> withInput(bundle: WorkerBundle, check: () -> Unit, trace: PreparationTrace,
                              input: (WorkerBundle, PreparationTrace) -> java.io.InputStream, use: (Path) -> T): T =
        trace.step("inputs") {
            if (inputCache != null) inputCache.use(bundle, check, { input(bundle, trace) }, trace, use)
            else use(cache.stage(bundle, check, { input(bundle, trace) }, trace))
        }
    private fun copyTree(source: Path, destination: Path, checkActive: () -> Unit) {
        WorkerTrees.copy(source, destination, checkActive)
    }
}

/** Resolve and verify this iteration's model/data/include trees, rather than the experiment's entire corpus. */
internal fun iterationInputPaths(cases: List<WorkCase>): List<String> = cases.flatMap { case ->
    listOfNotNull(case.problem.model, case.problem.data) + case.problem.includeDirs +
        (case.executionCase ?: case.problem.benchCase)?.inputs.orEmpty().filter { it.root == BenchInputRoot.CORPUS }.map { "lab-corpus/${it.path}" }
}.filter { it == "lab-corpus" || it.startsWith("lab-corpus/") }
    .map { it.removePrefix("lab-corpus").removePrefix("/") }.distinct()

/** Source-root paths planned for this iteration's cases, overlaid when the target built from source on another platform. */
internal fun iterationSourcePaths(cases: List<WorkCase>): List<String> = cases.flatMap { case ->
    (case.executionCase ?: case.problem.benchCase)?.inputs.orEmpty()
        .filter { it.root == BenchInputRoot.SOURCE }.map { it.path }
}.distinct()

internal fun applySourceOverlay(destination: Path, overlay: List<Pair<String, Path>>, checkActive: () -> Unit) {
    if (overlay.isEmpty()) return
    val canonical = destination.toRealPath()
    for ((relative, source) in overlay) {
        checkActive()
        val target = destination.resolve(safeRelative(relative))
        Files.createDirectories(target.parent)
        require(target.parent.toRealPath().startsWith(canonical) && !Files.isSymbolicLink(target)) { "staged source input escapes worktree" }
        if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            require(Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS) && hashFile(target) == hashFile(source)) {
                "staged source input conflicts with worktree file: $relative"
            }
        } else {
            Files.copy(source, target)
        }
    }
}
