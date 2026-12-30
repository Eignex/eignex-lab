package com.eignex.lab

import com.eignex.lab.analysis.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class Overhaul6VerificationTest {
    private val source = "a".repeat(64)
    private val witness = "v x=1"
    private val problem = Problem("xcsp3-suite", "prob-1", collection = "xcsp3-suite", format = "XCSP3")

    private fun record(objective: String, proven: Boolean = false, state: String = LabCheck.VALID): JsonObject = buildJsonObject {
        put("solver", "klause")
        put("kind", "optimize")
        put("feasible", true)
        put("maximize", false)
        put("proven", proven)
        put("objective", objective.toDouble())
        put("exactObjective", objective)
        put("budgetMs", 1000)
        put("timeToBestMs", 10)
        put("sourceHashes", buildJsonObject { put("model", source) })
        put("finalWitness", witness)
        put("labCheck", buildJsonObject {
            put("state", state)
            put("policy", Policies.XCSP3)
            put("checkerSha256", "b".repeat(64))
            put("witnessSha256", sha256Hex(witness.toByteArray()))
            put("sourceSha256", buildJsonObject { put("model", source) })
        })
    }

    private fun retainJob(store: Store, obj: String, proven: Boolean = false, name: String = "job"): Long {
        val id = store.create(name, "main", emptyList(), experiment = ExperimentSpec(name, emptyList()))
        store.plan(
            id, listOf(PlannedArm(Arm("a", emptyMap()), "sha")), listOf(problem),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 1L),
        )
        store.commandStarted(id, 0)
        val rec = record(obj, proven)
        store.caseRecord(id, 0, JsonObject(rec - "labCheck").toString())
        store.commandFinished(id, 0, 0)
        store.plans.caseCheck(id, 0, rec.getValue("labCheck").toString())
        store.finish(id, Status.DONE)
        return id
    }

    @Test
    fun `problem_evidence materializes checked points, updates incrementally on caseCheck, and cleans up on job deletion`() {
        val db = testDir("overhaul6-evidence").resolve("lab.db")
        val store = Store(db)
        val claimJob = retainJob(store, "100", proven = true, name = "claim")
        val betterJob = retainJob(store, "90", proven = false, name = "better")

        // First call populates problem_evidence_indexed and finds the counterexample.
        val first = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals(OptimumAssessment.CONTRADICTED, OptimumClaims.assessment(first.record)?.state)
        assertEquals(betterJob, OptimumClaims.assessment(first.record)?.evidenceJob)

        // Materialized index is now populated and served directly without scanning full witnesses.
        val indexed = assertNotNull(store.plans.readProblemEvidence(problem.collection, problem.problem))
        assertEquals(2, indexed.size)

        // Adding a newer even-better checked point updates problem_evidence incrementally via caseCheck.
        val bestJob = retainJob(store, "80", proven = false, name = "best")
        val refreshed = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals("80", OptimumClaims.assessment(refreshed.record)?.counterexampleObjective)
        assertEquals(bestJob, OptimumClaims.assessment(refreshed.record)?.evidenceJob)

        // Deleting a job cascades out of problem_evidence cleanly.
        assertTrue(store.deleteJob(bestJob))
        val afterDelete = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals("90", OptimumClaims.assessment(afterDelete.record)?.counterexampleObjective)
        assertEquals(betterJob, OptimumClaims.assessment(afterDelete.record)?.evidenceJob)

        // Updating a checked case's record (e.g., DbCompaction) invalidates the watermark rather than dropping evidence.
        val compactedRecord = JsonObject(record("90", false) - "labCheck" + ("compacted" to JsonPrimitive(true))).toString()
        java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { conn ->
            conn.prepareStatement("UPDATE cases SET record = ? WHERE job_id = ? AND idx = 0").use { s ->
                s.setString(1, compactedRecord)
                s.setLong(2, betterJob)
                s.executeUpdate()
            }
        }
        assertNull(store.plans.readProblemEvidence(problem.collection, problem.problem))
        val afterCompact = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals(OptimumAssessment.CONTRADICTED, OptimumClaims.assessment(afterCompact.record)?.state)
        assertEquals(betterJob, OptimumClaims.assessment(afterCompact.record)?.evidenceJob)

        // Transitioning a checked command away from DONE removes its evidence; transitioning back to DONE restores it.
        java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { conn ->
            conn.prepareStatement("UPDATE commands SET status = 'QUEUED' WHERE job_id = ? AND idx = 0").use { s ->
                s.setLong(1, betterJob)
                s.executeUpdate()
            }
        }
        val whileQueued = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals(OptimumAssessment.NO_COUNTEREXAMPLE, OptimumClaims.assessment(whileQueued.record)?.state)

        java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { conn ->
            conn.prepareStatement("UPDATE commands SET status = 'DONE' WHERE job_id = ? AND idx = 0").use { s ->
                s.setLong(1, betterJob)
                s.executeUpdate()
            }
        }
        val afterReDone = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals(OptimumAssessment.CONTRADICTED, OptimumClaims.assessment(afterReDone.record)?.state)
        assertEquals(betterJob, OptimumClaims.assessment(afterReDone.record)?.evidenceJob)

        // Large zstd-compacted lab_check payloads are inflated when syncing problem_evidence.
        val compressedJob = store.create("compressed", "main", emptyList(), experiment = ExperimentSpec("compressed", emptyList()))
        store.plan(
            compressedJob, listOf(PlannedArm(Arm("a", emptyMap()), "sha")), listOf(problem),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 1L),
        )
        store.commandStarted(compressedJob, 0)
        val rec70 = record("70", false)
        store.caseRecord(compressedJob, 0, JsonObject(rec70 - "labCheck").toString())
        store.commandFinished(compressedJob, 0, 0)
        val paddedCheck = JsonObject((rec70["labCheck"] as JsonObject) + ("reason" to JsonPrimitive("ok ".repeat(1500)))).toString()
        assertTrue(assertNotNull(StoredChecks.compact(paddedCheck)).startsWith(StoredChecks.PREFIX))
        store.plans.caseCheck(compressedJob, 0, paddedCheck)
        store.finish(compressedJob, Status.DONE)
        val afterCompressed = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals("70", OptimumClaims.assessment(afterCompressed.record)?.counterexampleObjective)
        assertEquals(compressedJob, OptimumClaims.assessment(afterCompressed.record)?.evidenceJob)

        // Pre-fix XCSP3 -v1 receipts are excluded from trusted optimum evidence under the bumped -v2 policy.
        assertTrue(Policies.XCSP3.endsWith("-v2"))
        val legacyJob = store.create("legacy-v1", "main", emptyList(), experiment = ExperimentSpec("legacy-v1", emptyList()))
        store.plan(
            legacyJob, listOf(PlannedArm(Arm("a", emptyMap()), "sha")), listOf(problem),
            Experiments.cases(1, 1, emptyList()), listOf("true" to 1L),
        )
        store.commandStarted(legacyJob, 0)
        val rec10 = record("10", false)
        store.caseRecord(legacyJob, 0, JsonObject(rec10 - "labCheck").toString())
        store.commandFinished(legacyJob, 0, 0)
        val v1Check = JsonObject((rec10["labCheck"] as JsonObject) + ("policy" to JsonPrimitive(Policies.XCSP3.replace("-v2", "-v1")))).toString()
        store.plans.caseCheck(legacyJob, 0, v1Check)
        store.finish(legacyJob, Status.DONE)
        val afterLegacy = OptimumClaims.qualify(store, store.plans.scoringCases(claimJob)).single()
        assertEquals("70", OptimumClaims.assessment(afterLegacy.record)?.counterexampleObjective)
        assertEquals(compressedJob, OptimumClaims.assessment(afterLegacy.record)?.evidenceJob)
    }

    @Test
    fun `Xcsp3Checker withCost ignores XML comments and rejects DOCTYPE or ENTITY XXE payloads`() {
        val commented = "<!-- <instantiation cost=\"999\"> --><instantiation><list>x</list><values>1</values></instantiation>"
        val rewritten = Xcsp3Checker.withCost(commented, "7")
        assertTrue(rewritten.startsWith("<!-- <instantiation cost=\"999\"> --><instantiation cost=\"7\">"), "got: $rewritten")

        val root = testDir("overhaul6-xcsp3").toFile()
        val model = root.resolve("m.xml").apply { writeText("<instance format=\"XCSP3\" type=\"CSP\"/>") }
        val xxe = """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><instantiation><list>x</list><values>&xxe;</values></instantiation>"""
        val case = CheckCase(
            record = buildJsonObject { put("solver", "klause"); put("kind", "satisfy") },
            sources = SourceFiles(model),
            witness = xxe,
        )
        val verdict = Xcsp3Checker().check(case, root)
        assertEquals(LabCheck.INVALID, verdict.state)
        assertContains(verdict.reason, "DTD/entity")
    }

    @Test
    fun `DockerReference hardens container isolation flags while preserving contract and bounded tails`() {
        val docker = DockerReference("solver-img", "lab-ref", "solver")
        val cmd = docker.command("c1", listOf("arg"), interactive = true)
        assertEquals(listOf("docker", "run", "--rm", "--log-driver", "none", "-i"), cmd.take(6))
        assertEquals("none", cmd[cmd.indexOf("--network") + 1])
        assertEquals("256", cmd[cmd.indexOf("--pids-limit") + 1])
        assertEquals("ALL", cmd[cmd.indexOf("--cap-drop") + 1])
        assertEquals("no-new-privileges", cmd[cmd.indexOf("--security-opt") + 1])
    }

    @Test
    fun `References compare checks all seeds for proven optimum disagreements`() {
        val p = Problem("s", "p", collection = "c")
        val ref = Reference("scip", maximize = false, objective = 10.0, feasible = true, proven = true, elapsedMs = 100, budgetMs = 10_000)
        fun case(seed: Long, obj: Double) = CaseResult(
            seed.toInt(), Status.DONE, p, "arm", seed = seed,
            record = Json.parseToJsonElement("""{"kind":"optimize","maximize":false,"feasible":true,"proven":true,"objective":$obj,"budgetMs":10000}"""),
        )
        // Seed 1 agrees with reference (10.0), seed 2 proves a conflicting optimum (15.0).
        val comparison = References.compare(listOf("arm"), listOf(case(1, 10.0), case(2, 15.0)), mapOf(p.referenceKey to ref))
        assertTrue(comparison.disagreements.any { "15.0" in it.reason && "10.0" in it.reason }, "expected seed 2 optimum disagreement, got ${comparison.disagreements}")
    }

    @Test
    fun `Compare unifies floating-point objective tolerance with References and Scoreboard`() {
        val a = Outcome(optimize = true, maximize = false, feasible = true, objective = 1480.0, proven = true, timeToBestMs = 1000, budgetMs = 10_000, error = false)
        val b = Outcome(optimize = true, maximize = false, feasible = true, objective = 1479.99999999, proven = true, timeToBestMs = 3000, budgetMs = 10_000, error = false)
        // Noise within References.same splits by time (0.75) instead of calling b a 1.0 objective winner.
        assertEquals(0.75, Compare.points(a, b), 1e-9)
    }

    @Test
    fun `Stats paired stays finite when an unsolved case omits budgetMs`() {
        val solved = CaseResult(0, Status.DONE, Problem("s", "p0"), "a", 1,
            Json.parseToJsonElement("""{"kind":"satisfy","feasible":true,"timeToBestMs":100,"budgetMs":1000}"""))
        val unsolvedZeroBudget = CaseResult(1, Status.DONE, Problem("s", "p0"), "b", 1,
            Json.parseToJsonElement("""{"kind":"satisfy","feasible":null,"budgetMs":0}"""))
        val paired = Stats.of(listOf("a", "b"), listOf(solved, unsolvedZeroBudget)).paired.single()
        assertTrue(paired.timeRatio.value.isFinite(), "expected finite time ratio, got ${paired.timeRatio}")
        assertTrue(paired.wilcoxonP.isFinite(), "expected finite wilcoxonP, got ${paired.wilcoxonP}")
    }

    @Test
    fun `ArtifactArchiver and JobDirArchiver skip in-progress partial and archiving temp files`() {
        val root = testDir("overhaul6-archivers")
        try {
            val hotArt = Files.createDirectories(root.resolve("hot-art"))
            val archArt = Files.createDirectories(root.resolve("arch-art"))
            val jobDir = Files.createDirectories(hotArt.resolve("42"))
            val sha = ExecutionStore.digest("complete")
            Files.writeString(jobDir.resolve(sha), "complete")
            Files.writeString(jobDir.resolve("$sha.partial"), "half-written")
            Files.writeString(jobDir.resolve(".archiving-tmp"), "temp")

            fun swap(first: Path, second: Path) {
                val parked = first.resolveSibling(".swap-${first.fileName}")
                Files.move(first, parked); Files.move(second, first); Files.move(parked, second)
            }
            val archiver = ArtifactArchiver(hotArt, archArt, { listOf(42L to 0L) }, { false }, graceMs = 0, swap = ::swap, flush = {}, clock = { 10_000L })
            assertEquals(listOf(42L), archiver.pass())
            val pack = assertNotNull(ArtifactPack.load(archArt.resolve("42")))
            assertEquals(setOf(sha), pack.index.entries.keys)
            assertEquals("complete", LocalArtifactStore(hotArt).open(42L, sha, verify = true).use { String(it.readAllBytes()) })
            assertFalse(Files.exists(archArt.resolve("42/$sha.partial")), "in-progress .partial blob must not be archived")
            assertFalse(Files.exists(archArt.resolve("42/.archiving-tmp")), "hidden temp file must not be archived")

            // JobDirArchiver also skips .partial files and removes stale .trimmed in finishRetirement.
            val hotJobs = Files.createDirectories(root.resolve("hot-jobs"))
            val archJobs = Files.createDirectories(root.resolve("arch-jobs"))
            val j7 = Files.createDirectories(hotJobs.resolve("7"))
            Files.writeString(j7.resolve("job.log"), "ok")
            Files.writeString(j7.resolve("upload.partial"), "half")
            Files.createDirectories(archJobs.resolve("7"))
            Files.writeString(archJobs.resolve("7/${JobFileNames.TRIMMED}"), "stale")
            val jobArchiver = JobDirArchiver(hotJobs, archJobs, { listOf(7L to 0L) }, graceMs = 0, flush = {}, clock = { 10_000L })
            assertEquals(listOf(7L), jobArchiver.pass())
            assertTrue(Files.exists(archJobs.resolve("7/job.log")))
            assertFalse(Files.exists(archJobs.resolve("7/upload.partial")))
            assertFalse(Files.exists(archJobs.resolve("7/${JobFileNames.TRIMMED}")))
        } finally {
            deleteTree(root)
        }
    }
}
