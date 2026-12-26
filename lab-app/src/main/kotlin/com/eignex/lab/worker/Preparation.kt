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

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path


internal fun workerEnvironment(mac: Boolean, environment: Map<String, String> = System.getenv()): Map<String, String> {
    val cache = environment["XDG_CACHE_HOME"] ?: if (mac) null else environment["LAB_WORKER_CACHE_ROOT"]?.let { "$it/consumer" }
    return environment.filterKeys {
        it in setOf("PATH", "HOME", "TMPDIR", "JAVA_HOME", "LANG", "LC_ALL", "LAB_CORPUS_MIRROR", "LAB_CORPUS_MIRROR_WRITE", "LAB_CORPUS_MAX_GB", "LAB_MAVEN_CENTRAL_MIRROR") || mac && it == "DOCKER_HOST"
    } + (cache?.let { mapOf("XDG_CACHE_HOME" to it) } ?: emptyMap()) +
        (if (environment["LAB_SHARED_INPUT_ROOT"] != null) mapOf("LAB_CORPUS_KEEP_PACKED" to "true") else emptyMap())
}

/** Read-only Git provenance/status calls must not rewrite a sealed case workspace's index stat cache.
 * Required writes still take their locks, and explicit process or repository runtime exports retain precedence. */
internal fun workerExecutionEnvironment(mac: Boolean, environment: Map<String, String> = System.getenv()): Map<String, String> =
    workerEnvironment(mac, environment) + ("GIT_OPTIONAL_LOCKS" to (environment["GIT_OPTIONAL_LOCKS"] ?: "0"))

/**
 * Set for a bench's `describe` and `plan` when the lab accepts declared input hashes in place of local bytes. A bench
 * that understands it may plan from an index and leave inputs unmaterialized; one that does not simply ignores it.
 */
internal const val DECLARED_INPUTS = "LAB_DECLARED_INPUTS"

/**
 * Set during the first-use materialization fallback after [SharedInputs.MissingInputs], so a bench that keeps planning
 * from committed indexes even when [DECLARED_INPUTS] is unset knows it must materialize the missing input bytes.
 */
internal const val MATERIALIZE_INPUTS = "LAB_MATERIALIZE_INPUTS"

/**
 * Path to a newline-delimited file of relative corpus paths missing from both the regional store and local disk during
 * [MATERIALIZE_INPUTS], allowing a bench to materialize only those unstored inputs instead of every selected collection.
 */
internal const val MATERIALIZE_INPUTS_FILE = "LAB_MATERIALIZE_INPUTS_FILE"

/** Keep both opening tool errors and trailing stack traces when preparation stderr exceeds [limit] chars. */
internal fun boundedPreparationStderr(text: String, limit: Int = 8192, head: Int = 2048): String {
    if (text.length <= limit) return text
    val markerTemplate = "\n... (%d chars truncated) ...\n"
    val maxMarker = markerTemplate.format(text.length).length
    if (limit <= maxMarker) return text.takeLast(limit)
    val headChars = head.coerceIn(0, limit - maxMarker)
    val tailChars = (limit - headChars - maxMarker).coerceAtLeast(0)
    val omitted = text.length - headChars - tailChars
    return text.take(headChars) + markerTemplate.format(omitted) + text.takeLast(tailChars)
}

/** Where a cloud preparation reads accepted build archives ([ReusableBuild]): the regional store, by content hash. */
internal interface AcceptedBuildStore {
    /** Whether the store holds [bundle]'s archive, so that the coordinator can accept it for this job and its solves read it. */
    fun holds(bundle: WorkerBundle): Boolean
    /** [bundle]'s archive bytes, verified by the reader against [bundle]; null when the store cannot provide them. */
    fun open(bundle: WorkerBundle): java.io.InputStream?
}

/** Preparation is a worker operation under the same supervisor, cgroup and ownership lease as solves. */
internal class PreparationExecutor(private val supervisor: ProcessSupervisor, private val cache: VerifiedCache,
                          private val builds: WorkerBuildCache, private val download: (WorkerBundle) -> java.io.InputStream,
                          private val os: String, private val arch: String,
                          private val shared: SharedInputs? = SharedInputs.environment(), private val inputSigner: String? = null,
                          private val inputCache: WorkerInputCache? = null, private val privateWorkspaces: WorkerWorkspaces? = null,
                          private val trace: PreparationTrace = PreparationTrace(), private val archives: WorkerArchiveCache? = null,
                          private val nativeTrees: NativePreparedTrees? = null, private val nativeJob: Long? = null,
                          private val acceptedBuilds: AcceptedBuildStore? = null) {
    /**
     * [cachedSelections] looks accepted planner outputs up by selection key ([BenchSelections]). A verified hit skips that
     * arm's `describe`, `plan` and input pinning; a failed lookup is a miss, so the coordinator never blocks preparation.
     */
    fun run(manifest: WorkManifest, directory: Path, remainingRunMs: () -> Long?, remainingLeaseMs: () -> Long,
            selectProblems: (List<List<Problem>>) -> List<List<Problem>> = { it },
            cachedSelections: (List<String>) -> List<BenchSelectionEntry> = { emptyList() },
            preparationDeadline: Long? = null, upload: (Path) -> String): PreparationResult =
        builds.withDependenciesPinned {
            try {
                runPinned(manifest, directory, remainingRunMs, remainingLeaseMs, selectProblems, cachedSelections, preparationDeadline, upload)
            } catch (failure: SharedInputs.DeclaredInputMismatch) {
                // Replacing the worker cannot repair the recipe's input identity. Report it through the
                // permanent preparation-failure path instead of spending the worker-crash retry budget.
                throw WorkerBuildFailure(failure.detail)
            }
        }

    private fun runPinned(manifest: WorkManifest, directory: Path, remainingRunMs: () -> Long?, remainingLeaseMs: () -> Long,
                          selectProblems: (List<List<Problem>>) -> List<List<Problem>>,
                          cachedSelections: (List<String>) -> List<BenchSelectionEntry>, preparationDeadline: Long?,
                          upload: (Path) -> String): PreparationResult {
        Files.createDirectories(directory)
        val timeout = requireNotNull(manifest.preparationTimeoutSec)
        val expires = preparationDeadline ?: System.nanoTime() + timeout * 1_000_000_000
        fun remaining(): Long = minOf(remainingLeaseMs(), (expires - System.nanoTime()) / 1_000_000)
        fun checkActive() {
            if (remainingLeaseMs() <= 0) throw LeaseLost("preparation lease expired")
            check(remaining() > 0) { "preparation allowance expired" }
            if (remainingRunMs()?.let { it <= 0 } == true) throw RunDeadlineExceeded()
        }
        val replay = manifest.benchReplay
        // A supplemental platform preparation carries the primary preparation's frozen corpus so undeclared include
        // directories resolve the exact same files across machines regardless of persistent local corpus contents.
        val frozenCorpus = replay == null && (manifest.inputCorpus != null || manifest.sharedInputs.isNotEmpty())
        val sharing = if (replay == null) shared else null
        val corpus = Files.createDirectories(if (frozenCorpus || sharing == null) directory.resolve("corpus") else sharing.root)
        fun restoreCorpus(source: Path) {
            Files.walk(source).use { paths -> paths.forEach { file ->
                checkActive(); val target = corpus.resolve(source.relativize(file))
                if (Files.isDirectory(file)) Files.createDirectories(target) else Files.copy(file, target)
            } }
        }
        replay?.corpus?.let { bundle -> restoreCorpus(cache.stage(bundle, ::checkActive) { download(bundle) }) }
        if (!replay?.sharedInputs.isNullOrEmpty()) {
            requireNotNull(shared) { "replay shared inputs require configured transport" }.acquire(replay.sharedInputs, ::checkActive).use { restoreCorpus(it.directory) }
        }
        if (frozenCorpus) {
            trace.step("shared-inputs") {
                manifest.inputCorpus?.let { bundle -> restoreCorpus(cache.stage(bundle, ::checkActive) { download(bundle) }) }
                if (manifest.sharedInputs.isNotEmpty()) {
                    requireNotNull(shared) { "frozen shared inputs require configured transport" }.acquire(manifest.sharedInputs, ::checkActive).use { restoreCorpus(it.directory) }
                }
            }
        }
        val env = workerEnvironment(os == "mac") + (inputSigner?.let { mapOf("LAB_INPUT_SIGNER" to it) } ?: emptyMap())
        // A bench's `describe` and `plan` must select from committed metadata and indexes without network fetches.
        val offlineEnv = (env - setOf("LAB_CORPUS_MIRROR", "LAB_CORPUS_MIRROR_WRITE", MATERIALIZE_INPUTS)) + mapOf(
            "http_proxy" to "http://127.0.0.1:1",
            "https_proxy" to "http://127.0.0.1:1",
            "HTTP_PROXY" to "http://127.0.0.1:1",
            "HTTPS_PROXY" to "http://127.0.0.1:1",
            "all_proxy" to "socks5://127.0.0.1:1",
            "ALL_PROXY" to "socks5://127.0.0.1:1",
            "no_proxy" to "",
            "NO_PROXY" to "",
        )
        // Shared inputs are published by content hash and verified on every fetch, so the bench may plan from a corpus
        // index: it declares each input's sha256 and leaves the bytes unmaterialized (see SharedInputs.publish).
        // It may also declare an include directory by its files ([com.eignex.lab.bench.BenchInputTrees]), which are
        // then published and fetched one by one, so the directory need not be materialized either.
        val planEnv = if (sharing != null) offlineEnv + (DECLARED_INPUTS to "true") + (com.eignex.lab.bench.BenchInputTrees.ENVIRONMENT to "true") else offlineEnv
        val log = directory.resolve("setup.log"); val errors = directory.resolve("setup.err")
        fun run(tree: Path, command: String, output: Path = log, environment: Map<String, String> = env) {
            checkActive()
            val memoryBefore = BuildDiagnostics.cgroupMemoryEvents()
            var termination: ProcessTermination? = null
            val exit = trace.step("selection") { supervisor.run(Background.build(listOf("bash", "-c", command)), tree, environment, output, errors, timeout,
                graceMs = Experiments.STOP_GRACE_SEC * 1000, runRemainingMs = remainingRunMs(),
                observeTermination = { termination = it }, remainingLeaseMs = ::remaining) }
            if (exit != 0) {
                val memoryAfter = BuildDiagnostics.cgroupMemoryEvents()
                val oomKilled = BuildDiagnostics.oomKilled(memoryBefore, memoryAfter)
                val summary = BuildDiagnostics.describe(exit, termination, manifest.budget,
                    memoryBefore = memoryBefore, memoryAfter = memoryAfter)
                checkPreparationExit(exit, signal = termination?.signal, oomKilled = oomKilled) {
                    "preparation command failed ($summary): " + boundedPreparationStderr(Files.readString(errors))
                }
            }
        }
        val inputDigests = BenchInputDigests(::checkActive)
        val builtSelectionKeys = mutableMapOf<String, String?>()
        // Prepared archives keep the source's identity, on the declared output platform of a separate preparation.
        fun output(original: WorkerBundle): WorkerBundle = original.build?.preparation?.target?.let { target ->
            original.copy(os = target.os, arch = target.arch, build = null)
        } ?: original.copy(build = null)
        val reusedBundles = mutableMapOf<String, WorkerBundle>()
        val preparedBuilds = mutableListOf<PreparedBuild>()
        val corpusIdentity = sharing?.let { "shared:${it.identity}" } ?: "local"
        // A source identity the coordinator read from the commit at admission needs no tree: the key is known before the build.
        fun committedKey(arm: PlannedArm): String? = manifest.selectionSources[arm.sha]?.let { source ->
            val bench = requireNotNull(manifest.experiment.work.bench)
            BenchSelections.key(manifest.release, manifest.experiment.repository, bench, BenchRuns.request(bench, arm.arm), corpusIdentity, source)
        }
        val prepared = manifest.arms.map { it.sha }.distinct().associateWith { sha ->
            val bundle = manifest.bundles.single { it.commit == sha && it.os == os && it.arch == arch }
            var planSource: String? = null
            fun copy(built: Path, reused: ReusableBuild? = null): Path = trace.step("workspace") {
                val bench = manifest.experiment.work.bench
                val paths = if (replay == null) bench?.let { BenchRuns.workspaceInputs(built, it) } else null
                if (paths != null && replay == null) trace.step("selection") {
                    // The repository may declare broad planner identity inputs but a small runtime workspace.
                    // Bind keys to the complete verified build while it is pinned, before copying the declared subset.
                    val proof = if (Files.isRegularFile(built.parent.resolve("manifest.json"))) built.parent.resolve("verified.json")
                        else built.resolveSibling("${built.fileName}.verified.json")
                    inputDigests.receipt(built, proof)
                    // A reused archive holds only the workspace: its build's plan source came with it. A committed source
                    // from admission keys the plans without inventorying the build; a reused build keeps its own plan
                    // source for a later reuse that has no committed one.
                    val committed = manifest.selectionSources[sha]
                    planSource = if (reused != null) reused.planSource else if (committed != null) null else try {
                        BenchSelections.source(requireNotNull(bench), sha, built, ::checkActive, inputDigests)
                    } catch (_: IllegalArgumentException) { null } catch (_: java.io.IOException) { null }
                    for (arm in manifest.arms.filter { it.sha == sha }) builtSelectionKeys[arm.arm.label] = (committed ?: planSource)?.let { source -> try {
                        BenchSelections.key(manifest.release, manifest.experiment.repository, requireNotNull(bench),
                            BenchRuns.request(bench, arm.arm), corpusIdentity, source)
                    } catch (_: IllegalArgumentException) { null } }
                }
                privateWorkspaces?.copy(ExecutionStore.digest(sha), built, ::checkActive, paths)?.let { return@step it }
                val tree = directory.resolve("worktrees/$sha")
                if (paths == null) WorkerTrees.copy(built, tree, ::checkActive)
                else WorkerTrees.copySelected(built, tree, paths, ::checkActive)
                tree
            }
            fun acquireSource(consume: (Path) -> Unit) = trace.step("inputs") {
                if (inputCache != null) inputCache.use(bundle, ::checkActive, { download(bundle) }, trace, consume)
                else consume(cache.stage(bundle, ::checkActive, { download(bundle) }, trace))
            }
            /** The accepted archive of this very build, staged and verified in place of building; null builds as usual. */
            fun reuse(hint: ReusableBuild, store: AcceptedBuildStore): Path? {
                if (builds.identity(bundle) != hint.identity) {
                    println("worker accepted build: identity differs, building")
                    return null
                }
                val reused = output(bundle).copy(sha256 = hint.bundle.sha256, files = hint.bundle.files)
                val started = System.nanoTime()
                return try {
                    // The coordinator accepts it for this job only from the store, whichever node cache supplies its bytes.
                    if (!store.holds(reused)) throw java.io.IOException("accepted build archive is not in the regional store")
                    val download = { store.open(reused) ?: throw java.io.IOException("accepted build archive is unavailable") }
                    val tree = trace.step("inputs") {
                        inputCache?.use(reused, ::checkActive, download, trace) { copy(it, hint) }
                            ?: copy(cache.stage(reused, ::checkActive, download, trace), hint)
                    }
                    trace.cache("build", "hit", "reused-accepted", verificationMs = (System.nanoTime() - started) / 1_000_000,
                        bytes = reused.files.sumOf { it.bytes }, files = reused.files.size)
                    reusedBundles[sha] = reused
                    tree
                } catch (failure: Exception) {
                    // A lost lease or deadline ends the preparation; anything else about the hint only costs a build.
                    if (failure is ExecutionFenced || failure is RunDeadlineExceeded || failure is java.util.concurrent.CancellationException) throw failure
                    checkActive()
                    println("worker accepted build unusable, building: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(200)}")
                    directory.resolve("worktrees/$sha").takeIf { Files.exists(it, NOFOLLOW_LINKS) }?.let(::deleteTree)
                    for (arm in manifest.arms.filter { it.sha == sha }) builtSelectionKeys.remove(arm.arm.label)
                    planSource = null
                    null
                }
            }
            val hint = manifest.reusableBuilds?.firstOrNull { it.bundle.commit == sha }
            val reused = if (hint != null && acceptedBuilds != null && bundle.build != null && replay == null) reuse(hint, acceptedBuilds) else null
            val tree = reused ?: if (bundle.tree != null && nativeTrees != null) nativeTrees.use(bundle, ::checkActive) { tree, _ -> copy(tree) }
            else if (bundle.build != null) builds.withPreparedSource(bundle, manifest.budget, env, remainingRunMs, ::remaining, trace, ::acquireSource,
                declaredWorkspace = replay == null, distributionStore = shared?.asDistributionStore()) { copy(it) }
            else trace.step("inputs") {
                inputCache?.use(bundle, ::checkActive, { download(bundle) }, trace) { copy(it) }
                    ?: copy(cache.stage(bundle, ::checkActive, { download(bundle) }, trace))
            }
            // Offered builds were asked for: report this one so that a later preparation of the same build can reuse it.
            if (manifest.reusableBuilds != null && bundle.build != null && replay == null)
                preparedBuilds += PreparedBuild(sha, bundle.os, bundle.arch, if (reused != null) hint!!.identity else builds.identity(bundle), planSource)
            tree
        }
        val spec = manifest.experiment
        val bench = spec.work.bench
        val armPlans = linkedMapOf<String, com.eignex.lab.bench.BenchPlan>()
        if (bench != null) for (tree in prepared.values) inputDigests.receipt(tree, tree.resolveSibling("${tree.fileName}.verified.json"))
        var descriptor: com.eignex.lab.bench.BenchDescriptor? = replay?.descriptor
        var materialize: (List<String>) -> Unit = {}
        val reusedSelections = linkedMapOf<String, BenchSelectionEntry>()
        val plannedSelections = linkedMapOf<String, BenchSelectionEntry>()
        var planned = false
        if (replay != null) {
            armPlans.putAll(replay.plans)
            for (arm in manifest.arms) for (case in armPlans.getValue(arm.arm.label).cases) {
                val current = BenchRuns.pinned(case, prepared.getValue(arm.sha), corpus, digests = inputDigests)
                require(current.attributes["labInputDigest"] == case.attributes["labInputDigest"]) { "replay input bytes changed" }
            }
        } else if (bench != null) {
            val repositoryArms = BenchRuns.planningArms(manifest.arms)
            val keys = trace.step("selection") { repositoryArms.associate { arm -> arm.arm.label to try {
                if (arm.sha in manifest.selectionSources) committedKey(arm)
                else if (arm.arm.label in builtSelectionKeys) builtSelectionKeys[arm.arm.label]
                else BenchSelections.key(manifest.release, spec.repository, bench, BenchRuns.request(bench, arm.arm), arm.sha,
                    prepared.getValue(arm.sha), corpusIdentity, ::checkActive, inputDigests)
            } catch (_: IllegalArgumentException) { null } catch (_: java.io.IOException) { null } } }
            val found = keys.values.filterNotNull().distinct().takeIf { it.isNotEmpty() }?.let { wanted -> trace.step("selection") {
                try { cachedSelections(wanted).filter { it.key in wanted }.associateBy { it.key } }
                catch (failure: Exception) {
                    if (failure is ExecutionFenced || failure is LeaseLost || failure is RunDeadlineExceeded) throw failure
                    println("worker selection cache unavailable: ${failure.javaClass.simpleName}"); emptyMap()
                }
            } }.orEmpty()
            // Corpus bytes of a reused plan come from its shared inputs, checked on fetch; source bytes are checked here.
            fun reusable(entry: BenchSelectionEntry, tree: Path): Boolean = try {
                BenchCases.resources(entry.plan)
                val corpusPaths = BenchSelections.corpusPaths(entry.plan)
                (corpusPaths.isEmpty() || sharing != null && BenchSelections.covering(entry.sharedInputs, corpusPaths) != null) &&
                    BenchSelections.sourceDigest(entry.plan, tree, inputDigests) == entry.sourceDigest
            } catch (_: IllegalArgumentException) { false } catch (_: java.io.IOException) { false }
            fun plan(index: Int, arm: PlannedArm, key: String?) {
                val tree = prepared.getValue(arm.sha)
                planned = true
                val request = directory.resolve("bench-request-$index.json")
                Files.writeString(request, com.eignex.lab.bench.BenchProtocol.json.encodeToString(
                    com.eignex.lab.bench.BenchRequest.serializer(), BenchRuns.request(bench, arm.arm)))
                val prefix = "export LAB_WORKTREE=${quote(tree.toString())} LAB_CORPUS=${quote(corpus.toString())} LAB_REPOSITORY=${quote(spec.repository)} && "
                val descriptionFile = directory.resolve("bench-descriptor-$index.jsonl")
                run(tree, prefix + BenchRuns.invocation(tree, bench, "describe", offline = true), descriptionFile, planEnv)
                val current = com.eignex.lab.bench.BenchProtocol.json.decodeFromString<com.eignex.lab.bench.BenchDescriptor>(Files.readString(descriptionFile))
                descriptor?.let { require(it.id == current.id) { "bench arms name different suites" } }
                descriptor = current
                val planFile = directory.resolve("bench-plan-$index.jsonl")
                run(tree, prefix + BenchRuns.invocation(tree, bench, "plan", request.toString(), offline = true), planFile, planEnv)
                // Arms share one corpus, so whichever arm planned can materialize unstored declared inputs on first use.
                materialize = { missingPaths ->
                    val missingFile = directory.resolve("bench-missing-inputs.txt")
                    Files.writeString(missingFile, missingPaths.joinToString("\n", postfix = "\n"))
                    run(
                        tree,
                        prefix + BenchRuns.invocation(tree, bench, "plan", request.toString()),
                        directory.resolve("bench-materialized-plan.jsonl"),
                        env + (MATERIALIZE_INPUTS to "true") + (MATERIALIZE_INPUTS_FILE to missingFile.toString()),
                    )
                }
                val plan = com.eignex.lab.bench.BenchProtocol.json.decodeFromString<com.eignex.lab.bench.BenchPlan>(Files.readString(planFile))
                BenchCases.resources(plan)
                val runtime = BenchRuns.runtime(tree, bench)
                val pinned = plan.copy(cases = plan.cases.map { BenchRuns.pinned(it, tree, corpus, runtime, inputDigests, trustDeclared = sharing != null) })
                armPlans[arm.arm.label] = pinned
                if (key != null) plannedSelections[arm.arm.label] = BenchSelectionEntry(key, arm.arm.label, current, pinned,
                    BenchSelections.sourceDigest(pinned, tree, inputDigests))
            }
            for ((index, arm) in repositoryArms.withIndex()) {
                val key = keys[arm.arm.label]
                val hit = key?.let(found::get)?.takeIf { trace.step("selection") { reusable(it, prepared.getValue(arm.sha)) } }
                if (hit != null) {
                    descriptor?.let { require(it.id == hit.descriptor.id) { "bench arms name different suites" } }
                    descriptor = hit.descriptor
                    armPlans[arm.arm.label] = hit.plan
                    reusedSelections[arm.arm.label] = hit
                    // Every arm publishes its resolved plan and descriptor, whether planned here or reused.
                    Files.writeString(directory.resolve("bench-descriptor-$index.jsonl"), com.eignex.lab.bench.BenchProtocol.json.encodeToString(
                        com.eignex.lab.bench.BenchDescriptor.serializer(), hit.descriptor))
                    Files.writeString(directory.resolve("bench-plan-$index.jsonl"), com.eignex.lab.bench.BenchProtocol.json.encodeToString(
                        com.eignex.lab.bench.BenchPlan.serializer(), hit.plan))
                    trace.cache("selection", "hit", "accepted-selection")
                } else {
                    if (key != null) trace.cache("selection", "miss", if (key in found) "verification-failed" else "absent")
                    plan(index, arm, key)
                }
            }
            fun align() {
                val first = armPlans.values.firstOrNull() ?: error("a bench experiment needs at least one repository arm")
                val canonical = bench.frozenCases.ifEmpty { first.cases }
                for ((label, plan) in armPlans.toMap()) {
                    if (bench.frozenCases.isEmpty()) require(plan.cases.map(BenchCases::key).toSet() == canonical.map(BenchCases::key).toSet()) { "bench arms selected different workloads" }
                    armPlans[label] = BenchRuns.align(canonical, plan)
                }
                val baseline = armPlans.values.first()
                for (other in armPlans.values.drop(1)) BenchRuns.requirePairedControls(baseline, other)
            }
            try { align() } catch (failure: IllegalArgumentException) {
                // A planning arm disagrees with a reused plan: plan those arms too, so the cache never fails a job alone.
                if (reusedSelections.isEmpty() || !planned) throw failure
                for ((index, arm) in repositoryArms.withIndex()) if (reusedSelections.remove(arm.arm.label) != null) {
                    trace.cache("selection", "miss", "verification-failed")
                    plan(index, arm, keys[arm.arm.label])
                }
                align()
            }
            val selected = armPlans.values.first()
            for (arm in manifest.arms.filter { it.arm.values["backend"] == REFERENCE_BACKEND })
                armPlans[arm.arm.label] = BenchRuns.referencePlan(selected, arm.arm)
        }
        var benchPlan = armPlans.values.firstOrNull()
        val raw = if (benchPlan != null) listOf(benchPlan.cases.map(BenchRuns::problem))
            else listOf(listOf(Experiments.profileProblem(spec)))
        val selections = trace.step("selection") { selectProblems(raw) }
        if (benchPlan != null) {
            val keys = selections.single().map { BenchCases.key(requireNotNull(it.benchCase)) }.toSet()
            require(keys.isNotEmpty()) { "reference filter kept no workloads" }
            for ((label, plan) in armPlans.toMap()) armPlans[label] = plan.copy(cases = plan.cases.filter { BenchCases.key(it) in keys })
            benchPlan = benchPlan.copy(cases = benchPlan.cases.filter { BenchCases.key(it) in keys })
        } else require(selections == raw)

        println("worker selection verification: hashedFiles=${inputDigests.hashedFiles} reusedFiles=${inputDigests.reusedFiles} hashedBytes=${inputDigests.hashedBytes} reusedPlans=${reusedSelections.size}")
        val artifacts = mutableMapOf<String, String>()
        fun transfer(file: Path): String = trace.step("upload") { upload(file) }
        val plannedCases = armPlans.values.flatMap { it.cases }
        // A declared tree is published as its declared files, unless some case names that directory undeclared.
        val trees = plannedCases.flatMap { BenchRuns.declaredTrees(it).keys }.toSet()
        val undeclared = plannedCases.flatMap { it.inputs }.filter { it.sha256 == null }.map { it.root to it.path }.toSet()
        val treePaths = trees.filter { it.root == com.eignex.lab.bench.BenchInputRoot.CORPUS && (it.root to it.path) !in undeclared }.map { it.path }.toSet()
        val inputPaths = selections.flatten().flatMap { listOfNotNull(it.model, it.data) + it.includeDirs }
            .filter { it.startsWith("lab-corpus/") }.map { it.removePrefix("lab-corpus/") }.plus(
                plannedCases.flatMap { it.inputs }.filter { it.root == com.eignex.lab.bench.BenchInputRoot.CORPUS }.map { it.path }).distinct()
            .filterNot { it in treePaths }
        val declared = plannedCases.flatMap { it.inputs }
            .filter { it.root == com.eignex.lab.bench.BenchInputRoot.CORPUS && it.sha256 != null && it !in trees }.associate { it.path to it.sha256!! }
        // When no arm planned, the corpus was never fetched here: its accepted shared inputs stand in for publication.
        // Aligned arms resolved identical input digests, so any arm that did plan left every selected input resolvable.
        val sharedInputs = trace.step("shared-inputs") { when {
            sharing == null -> emptyList()
            frozenCorpus && manifest.sharedInputs.isNotEmpty() -> requireNotNull(
                BenchSelections.covering(manifest.sharedInputs, inputPaths)
            ) { "frozen primary shared inputs omitted a selected input" }
            frozenCorpus -> sharing.forRoot(corpus).publish(inputPaths, ::checkActive, declared)
            reusedSelections.isNotEmpty() && !planned -> requireNotNull(BenchSelections.covering(
                reusedSelections.values.flatMap { it.sharedInputs }, inputPaths)) { "accepted selection omitted a selected input" }
            else -> try { sharing.publish(inputPaths, ::checkActive, declared) }
                catch (missing: SharedInputs.MissingInputs) {
                    // First use of these bytes: plan once more without declared inputs so the bench materializes them here.
                    println("worker shared inputs: ${missing.paths.size} declared input(s) unstored, materializing")
                    materialize(missing.paths); sharing.publish(inputPaths, ::checkActive, declared)
                }
        } }
        val sourceTreePaths = trees.filter { it.root == com.eignex.lab.bench.BenchInputRoot.SOURCE && (it.root to it.path) !in undeclared }.map { it.path }.toSet()
        val declaredSources = plannedCases.flatMap { it.inputs }
            .filter { it.root == com.eignex.lab.bench.BenchInputRoot.SOURCE && it.sha256 != null && it !in trees }.associate { it.path to it.sha256!! }
        val stagedSourceInputs = linkedMapOf<String, Triple<Path, Path, String>>()
        for (arm in manifest.arms) {
            val plan = armPlans[arm.arm.label] ?: continue
            val tree = prepared[arm.sha] ?: continue
            val canonicalTree = tree.toRealPath()
            val original = manifest.bundles.single { it.commit == arm.sha && it.os == os && it.arch == arch }
            val held = original.files.associate { it.path to it.sha256 }
            val armSourcePaths = plan.cases.flatMap { it.inputs }
                .filter { it.root == com.eignex.lab.bench.BenchInputRoot.SOURCE }.map { it.path }.distinct()
                .filterNot { it in sourceTreePaths }
            for (relativeInput in armSourcePaths) {
                val target = tree.resolve(safeRelative(relativeInput))
                if (!Files.exists(target, NOFOLLOW_LINKS)) continue
                require(target.toRealPath().startsWith(canonicalTree)) { "source input escapes worktree" }
                val files = if (Files.isDirectory(target, NOFOLLOW_LINKS)) Files.walk(target).use { walk ->
                    walk.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.toList()
                } else listOf(target)
                for (file in files) {
                    checkActive()
                    require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath().startsWith(canonicalTree))
                    val relative = tree.relativize(file).toString().replace('\\', '/')
                    val sha = inputDigests.checksum(tree, file)
                    if (held[relative] == sha) continue
                    val previous = stagedSourceInputs[relative]
                    if (previous != null) require(previous.third == sha) { "arm source inputs disagree on staged file $relative" }
                    else stagedSourceInputs[relative] = Triple(tree, file, sha)
                }
            }
        }
        val sharedSourceInputs = if (sharing != null && stagedSourceInputs.isNotEmpty()) {
            trace.step("shared-inputs") {
                stagedSourceInputs.entries.groupBy { it.value.first }.flatMap { (tree, entries) ->
                    val paths = entries.map { it.key }
                    val declaredForTree = declaredSources.filterKeys { it in paths }
                    sharing.forRoot(tree).publish(paths, ::checkActive, declaredForTree)
                }.sortedBy { it.file.path }
            }
        } else emptyList()
        val sourceInputsBundle = if (sharing == null && stagedSourceInputs.isNotEmpty()) {
            trace.step("archive") {
                val stageRoot = directory.resolve("source-inputs-stage")
                Files.createDirectories(stageRoot)
                val selectedFiles = stagedSourceInputs.entries.sortedBy { it.key }.map { (relative, entry) ->
                    checkActive()
                    val dest = stageRoot.resolve(safeRelative(relative))
                    Files.createDirectories(dest.parent)
                    Files.copy(entry.second, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    dest
                }
                val dirs = selectedFiles.flatMap { file ->
                    generateSequence(stageRoot.relativize(file).parent) { it.parent }.map { it.toString().replace('\\', '/') + "/" }
                }.distinct().sorted()
                archiveInventory(stageRoot, directory.resolve("source-inputs.zip"),
                    manifest.bundles.first().copy(os = os, arch = arch, build = null, tree = null, toolchain = "source-inputs-v1"),
                    selectedFiles, dirs, ::checkActive)
                    .also { artifacts["preparation/source-inputs.zip"] = transfer(directory.resolve("source-inputs.zip")) }
            }
        } else null
        val selectionCache = plannedSelections.values.mapNotNull { entry ->
            val corpusPaths = BenchSelections.corpusPaths(entry.plan)
            if (corpusPaths.isEmpty()) entry
            else BenchSelections.covering(sharedInputs, corpusPaths)?.let { entry.copy(sharedInputs = it) }
        }
        /**
         * Whether an accepted archive reused for [sha] holds every source-root input its arms' plans name. A plan made
         * here may name files the bench wrote beside the build (generated inputs under build/): only an archive of
         * this tree carries those to the solves.
         */
        fun holdsPlannedSources(bundle: WorkerBundle, sha: String): Boolean {
            val held = bundle.files.associate { it.path to it.sha256 }
            val missing = manifest.arms.filter { it.sha == sha }.mapNotNull { armPlans[it.arm.label] }
                .flatMap { plan -> plan.cases.flatMap { it.inputs } }
                .filter { it.root == com.eignex.lab.bench.BenchInputRoot.SOURCE }.distinct()
                .filterNot { input ->
                    held[input.path]?.let { input.sha256 == null || it == input.sha256 }
                        ?: held.keys.any { it.startsWith(input.path + "/") }
                }
            if (missing.isNotEmpty()) println("worker accepted build lacks ${missing.size} planned source input(s): archiving this workspace")
            return missing.isEmpty()
        }
        val bundles = prepared.map { (sha, tree) ->
            val original = manifest.bundles.single { it.commit == sha && it.os == os && it.arch == arch }
            val output = output(original)
            fun publish(zip: Path, built: WorkerBundle): WorkerBundle {
                // Seed the solve input cache without a coordinator round trip.
                trace.step("cache-publication") { if (inputCache != null && built.os == os && built.arch == arch) {
                    inputCache.seed(built, tree, tree.resolveSibling("${tree.fileName}.archive-verified.json"), ::checkActive, trace)
                } }
                artifacts["preparation/$sha.zip"] = transfer(zip)
                return built
            }
            val reused = reusedBundles[sha]?.takeIf { holdsPlannedSources(it, sha) }
            if (reused != null) {
                // The accepted archive stays in the regional store under its hash: nothing to archive or upload.
                artifacts[preparationArtifact(reused)] = reused.sha256
                reused
            } else if (replay != null) {
                // TrustedQueueSources already copied this accepted input blob into the new job namespace.
                // Preserve its exact archive identity across changes to compression or archive inventory code.
                artifacts[preparationArtifact(original)] = original.sha256
                original
            } else if (nativeTrees != null && nativeJob != null && manifest.experiment.isBench && manifest.experiment.host == HostPlacement.LOCAL) {
                trace.step("local-handoff") {
                    val proof = tree.resolveSibling("${tree.fileName}.verified.json")
                    val (metadata, snapshot) = nativeTrees.publish(nativeJob, tree, proof, output, ::checkActive)
                    artifacts[preparationArtifact(snapshot)] = transfer(metadata)
                    trace.cache("handoff", "hit", "job-owned-snapshot", bytes = snapshot.files.sumOf { it.bytes }, files = snapshot.files.size)
                    snapshot
                }
            } else if (archives != null) trace.step("archive") { archives.use(tree, output, ::checkActive, trace, ::publish) }
            else {
                val zip = directory.resolve("$sha.zip")
                publish(zip, trace.step("archive") { archive(tree, zip, output, checkActive = ::checkActive) })
            }
        }
        val corpusBundle = if (sharing == null && Files.walk(corpus).use { files -> files.anyMatch { Files.isRegularFile(it, NOFOLLOW_LINKS) } }) {
            trace.step("archive") { archive(corpus, directory.resolve("corpus.zip"), manifest.bundles.first().copy(os = os, arch = arch, build = null, tree = null, toolchain = "corpus-v1"), checkActive = ::checkActive) }
                .also { artifacts["preparation/corpus.zip"] = transfer(directory.resolve("corpus.zip")) }
        } else null
        for (name in Files.list(directory).use { paths -> paths.map { it.fileName.toString() }.filter { it in setOf("setup.log", "setup.err") || it.endsWith(".jsonl") }.toList() }) {
            val path = directory.resolve(name)
            if (Files.isRegularFile(path)) artifacts["preparation/$name"] = transfer(path)
        }
        require(bundles.all { artifacts[preparationArtifact(it)] == it.sha256 } &&
            (corpusBundle == null || artifacts["preparation/corpus.zip"] == corpusBundle.sha256) &&
            (sourceInputsBundle == null || artifacts["preparation/source-inputs.zip"] == sourceInputsBundle.sha256))
        val cacheFile = directory.resolve("preparation-cache.json")
        Files.writeString(cacheFile, Json.encodeToString(trace.snapshot().caches))
        artifacts["preparation/cache.json"] = transfer(cacheFile)
        val timingFile = directory.resolve("preparation-timings.json")
        Files.writeString(timingFile, Json.encodeToString(trace.snapshot().timings))
        artifacts["preparation/timings.json"] = transfer(timingFile)
        trace.ready()
        val timings = trace.snapshot().timings
        println("worker preparation timing: " + timings.entries.joinToString(" ") { "${it.key}Ms=${it.value}" })
        return PreparationResult(selections, bundles, corpusBundle, artifacts = artifacts, sharedInputs = sharedInputs,
            benchPlan = benchPlan, benchDescriptor = descriptor, armPlans = armPlans, selectionCache = selectionCache,
            builds = preparedBuilds, sharedSourceInputs = sharedSourceInputs, sourceInputs = sourceInputsBundle)
    }
}

/** Archive inventory and stream are bounded independently; links and special files never leave a worker. */
internal fun archive(tree: Path, output: Path, identity: WorkerBundle, checkActive: () -> Unit): WorkerBundle {
    var total = 0L
    val directories = mutableListOf<String>()
    val paths = mutableListOf<Path>()
    Files.walkFileTree(tree, object : java.nio.file.SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
            checkActive()
            if (dir != tree) directories += tree.relativize(dir).toString().replace('\\', '/') + "/"
            return java.nio.file.FileVisitResult.CONTINUE
        }
        override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
            checkActive()
            require(attrs.isRegularFile)
            require(attrs.size() <= 32L * 1024 * 1024 * 1024 - total); total += attrs.size()
            paths.add(file)
            return java.nio.file.FileVisitResult.CONTINUE
        }
    })
    return archiveInventory(tree, output, identity, paths, directories, checkActive)
}
