package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.execution.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.web.*
import com.eignex.lab.cli.*

import com.eignex.lab.checker.*

import com.eignex.lab.bench.*
import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class CaseChecksTest {
    @Test fun `a leased shared-input view stands in for the job's corpus link, whatever became of it`() {
        val view = java.nio.file.Path.of("/data/.lab-inputs/views/abc")
        val problem = Problem("mse24", "ramsey/11/0", collection = "mse24", format = "WCNF",
            model = "lab-corpus/mse24/ramsey.wcnf.zst", data = "/home/ubuntu/corpus/d.dzn",
            includeDirs = listOf("lab-corpus/lib", "lab-source/include"))
        val located = problem.corpusIn(view)
        assertEquals("/data/.lab-inputs/views/abc/mse24/ramsey.wcnf.zst", located.model)
        assertEquals("/home/ubuntu/corpus/d.dzn", located.data)
        assertEquals(listOf("/data/.lab-inputs/views/abc/lib", "lab-source/include"), located.includeDirs)
        assertNull(problem.copy(model = null).corpusIn(view).model)
    }

    @ParameterizedTest
    @CsvSource("LP, true", "LP, false", "WBO, true")
    fun `formats without a checker retain their native record through ordinary checks and rechecks`(format: String, requested: Boolean) {
        val root = testDir("native-checks")
        try {
            val store = Store(root.resolve("lab.db"))
            val spec = ExperimentSpec("native", bench = BenchSpec("bench.json", sourceValidation = requested))
            val problem = Problem("fixture", "native", format = format)
            val id = store.create("native", "main", emptyList(), experiment = spec)
            store.plan(id, listOf(PlannedArm(Arm("native", emptyMap()), "revision")), listOf(problem),
                Experiments.cases(1, 1, emptyList()), listOf("retained native claim" to 1L))
            val record = """{"solver":"klause","kind":"optimize","feasible":true,"proven":true,"objective":7}"""
            store.caseRecord(id, 0, record)
            store.commandFinished(id, 0, 0)
            val checks = CaseChecks(store, { Checkers.of(Config(dataDir = root).paths) }) { _, _ -> }

            val result = coordinatorCheck(store, checks, id, 0)
            val projected = store.plans.cases(id).single().record!!.jsonObject
            if (format == "LP" && requested) {
                val receipt = LabCheck.parse(projected.getValue("labCheck").toString())
                assertNotNull(receipt)
                assertEquals(receipt, LabCheck.parse(result))
                assertEquals(LabCheck.UNSUPPORTED, receipt.state)
                assertEquals("none", receipt.checker)
                assertEquals("no independent source checker is registered for format LP", receipt.reason)
            } else {
                assertEquals(if (requested) "unchecked: no applicable source checker" else "not-required", result)
                assertFalse("labCheck" in projected)
            }
            val recheck = checks.recheck(id) { false }
            assertEquals(1, recheck.cases)
            assertEquals(0, recheck.checked)
            assertEquals(mapOf(LabCheck.UNSUPPORTED to 1), recheck.states)
            assertContains(recheck.outcomes.single().reason, format)
            assertFalse(recheck.outcomes.single().receiptWritten)
            assertEquals(record, store.plans.caseRecordText(id, 0))
            val afterRecheck = store.plans.cases(id).single().record
            assertEquals(projected, afterRecheck)
            val outcome = assertNotNull(Outcome.of(afterRecheck))
            assertEquals(true, outcome.feasible)
            assertEquals(7.0, outcome.objective)
            assertTrue(outcome.proven)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `MiniZinc completion receipts survive ordinary checks and rechecks without changing benchmark results`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("LAB_MINIZINC") != null)
        val root = testDir("mzn-recheck")
        try {
            val store = Store(root.resolve("lab.db"))
            val model = Files.writeString(root.resolve("model.mzn"), "var 1..4: x; solve maximize x;")
            val problem = Problem("fixture", "model", format = "MINIZINC", model = model.toString())
            val spec = ExperimentSpec("saved", bench = BenchSpec("bench.json", sourceValidation = true))
            val job = store.create("saved", "main", emptyList(), experiment = spec)
            store.plan(job, listOf(PlannedArm(Arm("saved", emptyMap()), "revision")), listOf(problem),
                Experiments.cases(1, 1, emptyList()), listOf("must never run" to 1L))
            val witness = "x = 2; _objective = 2;"
            val record = buildJsonObject {
                put("solver", "klause")
                put("kind", "optimize")
                put("maximize", true)
                put("feasible", true)
                put("proven", false)
                put("objective", 2)
                put("elapsedMs", 17)
                put("timeToBestMs", 5)
                put("finalWitness", witness)
                putJsonObject("stats") {
                    put("finalWitnessLevel", "model")
                    put("solveTime", "0.012")
                }
                putJsonObject("sourceHashes") { put("model", hashFile(model)) }
            }.toString()
            store.caseRecord(job, 0, record)
            store.commandFinished(job, 0, 0)
            val checks = CaseChecks(store, { Checkers.of(Config(dataDir = root).paths) }) { _, _ -> }
            val receipt = assertNotNull(LabCheck.parse(coordinatorCheck(store, checks, job, 0)))
            assertEquals(Policies.MINIZINC, receipt.policy)
            assertEquals(LabCheck.VALID, receipt.state, receipt.reason)
            assertEquals(sha256Hex(witness.toByteArray()), receipt.witnessSha256)
            assertEquals(mapOf("model" to hashFile(model)), receipt.sourceSha256)
            fun assertTiming() {
                val projected = store.plans.cases(job).single().record!!.jsonObject
                assertTrue(projected.getValue("labCheck").jsonObject.getValue("elapsedMs").jsonPrimitive.long > 0)
                val outcome = assertNotNull(Outcome.of(projected))
                assertEquals(12L, outcome.solveTimeMs)
                assertEquals(17L, outcome.elapsedMs)
                assertEquals(5L, outcome.timeMs)
                assertFalse(outcome.proven)
            }
            assertTiming()
            assertEquals(mapOf(LabCheck.VALID to 1), checks.recheck(job) { false }.states)
            assertTiming()
            assertEquals(record, store.plans.caseRecordText(job, 0))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `saved SDK cases report unsupported formats and check supported witnesses without changing producer records`() {
        val root = testDir("sdk-recheck")
        try {
            val store = Store(root.resolve("lab.db"))
            val model = root.resolve("model.cnf").also { Files.writeString(it, "p cnf 1 1\n1 0\n") }
            val spec = ExperimentSpec("saved", bench = BenchSpec("bench.json", sourceValidation = false))
            val cases = listOf("MPS", "DIMACS").map { format ->
                BenchCase(format, inputs = listOf(BenchInput("model.cnf", role = "model", sha256 = hashFile(model))),
                    attributes = mapOf("recordSchema" to "solver-v1", "format" to format))
            }
            val problems = cases.map { BenchRuns.problem(it).copy(model = model.toString()) }
            val id = store.create("saved", "main", emptyList(), experiment = spec)
            store.plan(id, listOf(PlannedArm(Arm("saved", emptyMap()), "revision")), problems,
                Experiments.cases(2, 1, emptyList()), List(2) { "must never run" to 1L })
            for ((index, case) in cases.withIndex()) {
                val details = buildJsonObject {
                    put("solver", "klause"); put("feasible", true); put("finalWitness", "v 1 0")
                    put("validationPolicy", "original-producer-policy")
                    putJsonObject("sourceHashes") { put("model", hashFile(model)) }
                }
                val result = BenchResult(case.id, details = details)
                store.caseRecord(id, index, BenchRuns.record(BenchProtocol.json.encodeToString(BenchResult.serializer(), result), case, 0))
                store.commandFinished(id, index, 0)
            }
            val original = cases.indices.map { store.plans.caseRecordText(id, it) }
            val historical = LabCheck("retired-mps-policy", LabCheck.VALID, "historical", "retired-checker")
            store.plans.caseCheck(id, 0, historical.json())
            val checks = CaseChecks(store, {
                SourceChecker(listOf(DimacsChecker()), SourceLocator(root.toFile()), root.resolve("scratch").toFile())
            }) { _, _ -> }

            val report = checks.recheck(id) { false }

            assertEquals(2, report.cases)
            assertEquals(1, report.checked)
            assertEquals(mapOf(LabCheck.UNSUPPORTED to 1, LabCheck.VALID to 1), report.states)
            assertEquals(listOf(DimacsChecker().policy), report.policies)
            assertEquals(listOf(0, 1), report.outcomes.map { it.index })
            assertFalse(report.outcomes[0].receiptWritten)
            assertTrue(report.outcomes[1].receiptWritten)
            assertContains(report.outcomes[0].reason, "MPS")
            val records = store.plans.cases(id).map { it.record!!.jsonObject }
            assertEquals(historical, LabCheck.parse(records[0].getValue("labCheck").toString()))
            val receipt = LabCheck.parse(records[1].getValue("labCheck").toString())!!
            assertEquals(mapOf("model" to hashFile(model)), receipt.sourceSha256)
            assertEquals(sha256Hex("v 1 0".toByteArray()), receipt.witnessSha256)
            assertTrue(receipt.elapsedMs >= 0)
            assertEquals(original, cases.indices.map { store.plans.caseRecordText(id, it) })
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `saved rechecks report absent records and claims and exclude unfinished or failed cases`() {
        val root = testDir("recheck-outcomes")
        try {
            val store = Store(root.resolve("lab.db"))
            val id = store.create("saved", "main", emptyList(), experiment = ExperimentSpec("saved", bench = BenchSpec("bench.json")))
            val problems = (0..4).map { Problem("fixture", "$it", format = "DIMACS") }
            store.plan(id, listOf(PlannedArm(Arm("saved", emptyMap()), "revision")), problems,
                Experiments.cases(5, 1, emptyList()), List(5) { "must never run" to 1L })
            store.commandFinished(id, 0, 0) // no record
            store.caseRecord(id, 1, "[]")
            store.commandFinished(id, 1, 0)
            store.caseRecord(id, 2, """{"solver":"klause","feasible":false,"proven":true}""")
            store.commandFinished(id, 2, 0)
            store.commandFinished(id, 3, 1)
            val checks = CaseChecks(store, { Checkers.of(Config(dataDir = root).paths) }) { _, _ -> }

            val report = checks.recheck(id) { false }

            assertEquals(3, report.cases)
            assertEquals(0, report.checked)
            assertEquals(mapOf(LabCheck.NOT_RUN to 2, "skipped" to 1), report.states)
            assertContains(report.outcomes[0].reason, "no retained record")
            assertContains(report.outcomes[1].reason, "not a JSON object")
            assertContains(report.outcomes[2].reason, "no Klause solution claim")
            assertTrue(report.outcomes.none { it.receiptWritten })
            assertTrue(report.policies.isEmpty())
            val cancelled = checks.recheck(id) { true }
            assertEquals(3, cancelled.cases)
            assertTrue(cancelled.outcomes.isEmpty())
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `recheck setup failures are explicit and historical reports remain readable`() {
        val root = testDir("recheck-failure")
        try {
            val store = Store(root.resolve("lab.db"))
            val id = store.create("saved", "main", emptyList(), experiment = ExperimentSpec("saved", bench = BenchSpec("bench.json")))
            store.plan(id, listOf(PlannedArm(Arm("saved", emptyMap()), "revision")), listOf(Problem("fixture", "p", format = "MPS")),
                Experiments.cases(1, 1, emptyList()), listOf("must never run" to 1L))
            store.commandFinished(id, 0, 0)
            val checks = CaseChecks(store, { error("checker setup unavailable") }) { _, _ -> }
            val report = checks.recheck(id) { false }
            assertEquals(1, report.cases)
            assertEquals(0, report.checked)
            assertEquals(mapOf(LabCheck.NOT_RUN to 1), report.states)
            assertContains(report.outcomes.single().reason, "checker setup unavailable")
            assertEquals(report, Json.decodeFromString<RecheckResult>(Json.encodeToString(RecheckResult.serializer(), report)))
            val old = Json.decodeFromString<RecheckResult>("""{"job":12211,"cases":0,"checked":0,"states":{},"policies":[]}""")
            assertTrue(old.outcomes.isEmpty())
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `historical source checks retain the original mirror after repository defaults change`() {
        val root = testDir("checker-history")
        try {
            val config = Config(dataDir = root)
            val historical = Json.decodeFromString<ExperimentSpec>("""{"name":"old","problems":[{"suite":"s"}]}""")
            assertNull(checkerRepository(historical))
            assertEquals(config.mirror, checkerMirror(config.paths, checkerRepository(historical)))
            assertEquals(config.mirror, checkerMirror(config.paths, "Eignex/klause"))
            val bench = ExperimentSpec("new", repository = "Eignex/example", bench = BenchSpec("bench.json"))
            assertEquals(bench.repository, checkerRepository(bench))
            assertEquals(Repositories.mirror(config.paths, bench.repository), checkerMirror(config.paths, bench.repository))
            val current = Repositories.mirror(config.paths, "Eignex/klause")
            Files.createDirectories(current)
            assertEquals(current, checkerMirror(config.paths, "Eignex/klause"))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `bench source check requests dispatch the preserved solver record and keep its envelope`() {
        val root = testDir("bench-checks-")
        try {
            val model = root.resolve("model.txt").also { Files.writeString(it, "source") }
            val store = Store(root.resolve("lab.db"))
            var checked = 0
            val adapter = object : FormatChecker {
                override val format = "FIXTURE"
                override val policy = "fixture-v1"
                override val checker = "fixture"
                override fun check(case: CheckCase, work: File): Verdict {
                    assertEquals("source", case.sources.model.readText())
                    assertEquals("witness", case.witness)
                    checked++
                    return Verdict(LabCheck.VALID, "accepted")
                }
            }
            val checks = CaseChecks(store, { SourceChecker(listOf(adapter), SourceLocator(root.toFile()), root.resolve("scratch").toFile()) }) { _, _ -> }
            for (requested in listOf(false, true)) {
                val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json", sourceValidation = requested))
                val case = BenchCase("p", attributes = mapOf("recordSchema" to "solver-v1"))
                val problem = Problem("bench", "p", format = "FIXTURE", model = model.toString(), benchCase = case)
                val id = store.create(spec.name, "main", emptyList(), experiment = spec)
                val plans = Experiments.cases(1, 1, emptyList())
                store.plan(id, Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }, listOf(problem), plans, plans.map { "true" to 10L })
                val result = BenchResult(case.id, details = buildJsonObject {
                    put("solver", "klause"); put("feasible", true); put("finalWitness", "witness")
                    putJsonObject("sourceHashes") { put("model", hashFile(model)) }
                })
                store.caseRecord(id, 0, BenchRuns.record(BenchProtocol.json.encodeToString(BenchResult.serializer(), result), case, 0))
                assertEquals(if (requested) LabCheck.VALID else "not-required",
                    LabCheck.parse(coordinatorCheck(store, checks, id, 0))?.state ?: "not-required")
                val record = store.plans.cases(id).single().record!!.jsonObject
                assertEquals(requested, "labCheck" in record)
                assertEquals(result, BenchRuns.result(record.toString()))
            }
            assertEquals(1, checked)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `coordinator case checks fast-path non-validated jobs and let higher-priority jobs claim freed slots`() {
        val root = testDir("coordinator-checks-")
        try {
            val model = root.resolve("model.txt").also { Files.writeString(it, "source") }
            val store = Store(root.resolve("lab.db"))
            val benchCase = BenchCase("p1", attributes = mapOf("recordSchema" to "solver-v1"))
            val problem = Problem("bench", "p1", format = "FIXTURE", model = model.toString(), benchCase = benchCase)
            val resultJson = BenchRuns.record(
                BenchProtocol.json.encodeToString(
                    BenchResult.serializer(),
                    BenchResult(benchCase.id, details = buildJsonObject {
                        put("solver", "klause"); put("feasible", true); put("finalWitness", "witness")
                        putJsonObject("sourceHashes") { put("model", hashFile(model)) }
                    }),
                ),
                benchCase,
                0,
            )

            // Low-priority job requesting validation with >64 cases so it fills MAX_PENDING.
            val slowSpec = ExperimentSpec("slow-validated", bench = BenchSpec("bench.json", sourceValidation = true), priority = -1)
            val slowJob = store.create("slow-validated", "main", emptyList(), experiment = slowSpec, priority = -1)
            val slowCases = (0 until 80).map { Case(0, 0, it.toLong()) }
            store.plan(slowJob, listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))), listOf(problem), slowCases,
                slowCases.map { "true" to 10L })
            for (i in 0 until 80) store.caseRecord(slowJob, i, resultJson)

            // High-priority job also requesting validation.
            val highSpec = ExperimentSpec("high-validated", bench = BenchSpec("bench.json", sourceValidation = true), priority = 100)
            val highJob = store.create("high-validated", "main", emptyList(), experiment = highSpec, priority = 100)
            store.plan(highJob, listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))), listOf(problem), listOf(Case(0, 0, 0L)),
                listOf("true" to 10L))
            store.caseRecord(highJob, 0, resultJson)

            // Unvalidated job that must return not-required immediately even while MAX_PENDING is full.
            val plainSpec = ExperimentSpec("plain", bench = BenchSpec("bench.json", sourceValidation = false), priority = 0)
            val plainJob = store.create("plain", "main", emptyList(), experiment = plainSpec)
            store.plan(plainJob, listOf(PlannedArm(Arm("base", emptyMap()), "a".repeat(40))), listOf(problem), listOf(Case(0, 0, 0L)),
                listOf("true" to 10L))

            val firstEntered = java.util.concurrent.CountDownLatch(1)
            val releaseFirst = java.util.concurrent.CountDownLatch(1)
            val secondEntered = java.util.concurrent.CountDownLatch(1)
            val releaseRest = java.util.concurrent.CountDownLatch(1)
            val seen = java.util.concurrent.atomic.AtomicInteger(0)
            val adapter = object : FormatChecker {
                override val format = "FIXTURE"
                override val policy = "fixture-v1"
                override val checker = "fixture"
                override fun check(case: CheckCase, work: File): Verdict {
                    val n = seen.incrementAndGet()
                    if (n == 1) {
                        firstEntered.countDown()
                        releaseFirst.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    } else if (n == 2) {
                        secondEntered.countDown()
                        releaseRest.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    return Verdict(LabCheck.VALID, "accepted")
                }
            }
            val checks = CaseChecks(store, { SourceChecker(listOf(adapter), SourceLocator(root.toFile()), root.resolve("scratch").toFile()) }) { _, _ -> }
            val woken = java.util.concurrent.Semaphore(0)
            CoordinatorCaseChecks(store, checks, { _, _ -> }, woken::release).use { coordinator ->
                // Fill all 64 async slots with slowJob.
                for (i in 0 until 80) assertNull(coordinator.check(slowJob, i))
                assertTrue(firstEntered.await(10, java.util.concurrent.TimeUnit.SECONDS))

                // Plain (non-validated) job still completes synchronously even with 64 async checks pending.
                assertEquals("not-required", coordinator.check(plainJob, 0))
                // High-priority validated job waits while all 64 slots are unfinished.
                assertNull(coordinator.check(highJob, 0))

                // Let the first slowJob check finish (without harvesting slowJob[0] yet): highJob observed first can claim the freed slot.
                releaseFirst.countDown()
                assertTrue(woken.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(secondEntered.await(10, java.util.concurrent.TimeUnit.SECONDS))
                assertNull(coordinator.check(highJob, 0), "highJob submits into the freed slot")

                // Harvest slowJob[0] while the remaining checks finish.
                assertNotNull(coordinator.check(slowJob, 0))
                releaseRest.countDown()
                while (coordinator.check(highJob, 0) == null) {
                    assertTrue(woken.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }
}

/** Case [index] of [job] through the coordinator's check of a finished case ([CoordinatorCaseChecks]): its verdict, once done. */
internal fun coordinatorCheck(store: Store, checks: CaseChecks, job: Long, index: Int, log: (Long, String) -> Unit = { _, _ -> }): String {
    val done = java.util.concurrent.Semaphore(0)
    CoordinatorCaseChecks(store, checks, log, done::release).use { coordinator ->
        while (true) {
            coordinator.check(job, index)?.let { return it }
            assertTrue(done.tryAcquire(60, java.util.concurrent.TimeUnit.SECONDS), "case $index of job $job was not checked")
        }
    }
}
