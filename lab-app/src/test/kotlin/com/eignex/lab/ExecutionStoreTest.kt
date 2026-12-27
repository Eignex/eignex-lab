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

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.*

class ExecutionStoreTest {
    @Test fun `journal pressure keeps a waiting worker's session without draining it`() {
        val id = job(problems = 3); bind(id)
        val before = store.job(id)!!
        assertFailsWith<SolveAdmissionHeld> {
            store.execution.claim("s", token, "alloc-s", 1001, allowNewSolve = { false }, waitWhenHeld = true)
        }
        assertEquals(Desired.RUN, store.execution.session("s")!!.desired)
        assertEquals(0, store.execution.events(id).count { it.detail == "held:journal-pressure" })
        assertTrue(store.job(id)!!.commands.all { it.status == Status.QUEUED && it.host == null })
        // Once the journal drains, the same session claims normally.
        val claim = assertNotNull(store.execution.claim("s", token, "alloc-s", 1002, waitWhenHeld = true))
        assertTrue(claim.indices.isNotEmpty())
        assertEquals(before.priority, store.job(id)!!.priority)
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `journal pressure replays owned paired rows before declining new claims`() {
        val id = job(problems = 3); bind(id)
        val before = store.job(id)!!
        val owned = store.execution.claim("s", token, "alloc-s", 1001)!!
        assertEquals(owned, Store(file).execution.claim("s", token, "alloc-s", 1002,
            allowNewSolve = { error("owned claim replay must precede the new-admission gate") }))
        assertEquals(Desired.RUN, store.execution.session("s")!!.desired)
        store.execution.renew(owned.owner, 1003)
        store.execution.phase(owned.owner, "executing", 1004)
        store.execution.phase(owned.owner, "uploading", 1005)
        assertTrue(store.execution.commit(owned.owner, result(owned), 1006))
        assertTrue(store.execution.commit(owned.owner, result(owned), 1007))
        assertNull(store.execution.claim("s", token, "alloc-s", 1008, allowNewSolve = { false }))
        assertEquals(Desired.DRAIN, store.execution.session("s")!!.desired)
        repeat(4) { assertNull(store.execution.claim("s", token, "alloc-s", 1009, allowNewSolve = { false })) }
        assertEquals(1, store.execution.events(id).count { it.detail == "held:journal-pressure" })
        assertEquals(1, store.execution.accepted(id).size)
        val after = store.job(id)!!
        assertEquals(before.experiment, after.experiment); assertEquals(before.priority, after.priority)
        assertEquals(before.paused, after.paused); assertEquals(before.runMs, after.runMs)
        assertTrue(after.commands.filter { it.index !in owned.indices }.all { it.status == Status.QUEUED && it.host == null })
        assertEquals(0, store.execution.failureCount(id))
    }

    @Test fun `simultaneous ordinary and pressure claims either preserve one owner or atomically drain idle`() {
        val second = Store(file)
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(12) { round ->
                val id = job(); val session = "pressure-race-$round"; val allocation = "alloc-$session"
                bind(id, session)
                val start = java.util.concurrent.CountDownLatch(1)
                val ordinary = pool.submit(Callable { start.await(); store.execution.claim(session, token, allocation, 1001) })
                val pressured = pool.submit(Callable { start.await(); second.execution.claim(session, token, allocation, 1001, allowNewSolve = { false }) })
                start.countDown()
                val a = ordinary.get(5, java.util.concurrent.TimeUnit.SECONDS)
                val b = pressured.get(5, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(a, b, "a concurrent pressure request cannot drain between assigning and replaying ownership")
                if (a == null) {
                    assertEquals(Desired.DRAIN, store.execution.session(session)!!.desired)
                    assertFalse(store.execution.hasActiveAttempt(session))
                    assertTrue(store.job(id)!!.commands.all { it.host == null })
                } else {
                    assertEquals(Desired.RUN, store.execution.session(session)!!.desired)
                    assertEquals(a, store.execution.claim(session, token, allocation, 1002, allowNewSolve = { false }))
                    store.execution.phase(a.owner, "uploading", 1003)
                    assertTrue(store.execution.commit(a.owner, result(a), 1004))
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun `pressure retirement and worker registration serialize without revoking owned rows`() {
        val second = Store(file); val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(12) { round ->
                val id = job(); val session = "registration-race-$round"; val allocation = "alloc-$session"
                store.execution.createSession(session, id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000)
                val start = java.util.concurrent.CountDownLatch(1)
                val retired = pool.submit(Callable { start.await(); store.execution.loseUnallocatedSession(session, "journal-pressure", 1001) })
                val bound = pool.submit(Callable {
                    start.await()
                    try { second.execution.bind(session, token, allocation, "node", "release-1", 1001) }
                    catch (_: ExecutionFenced) { null }
                })
                start.countDown()
                if (retired.get(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    assertNull(bound.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(Desired.STOP, store.execution.session(session)!!.desired)
                    assertFailsWith<ExecutionFenced> { store.execution.claim(session, token, allocation, 1002) }
                } else {
                    assertNotNull(bound.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertNull(store.execution.claim(session, token, allocation, 1002, allowNewSolve = { false }))
                    assertEquals(Desired.DRAIN, store.execution.session(session)!!.desired)
                }
                assertFalse(store.execution.hasActiveAttempt(session))
                assertTrue(store.job(id)!!.commands.all { it.host == null && it.status == Status.QUEUED })
                assertTrue(store.execution.accepted(id).isEmpty())
            }
        } finally { pool.shutdownNow() }
    }

    private fun checkpoint(elapsed: Long, cpu: Long, retirement: String? = null) = ResourceCheckpoint(elapsed,
        budget, "cgroup-v2-hard", "200000 100000", (budget.memoryMiB * 1024L * 1024).toString(),
        mapOf("cpu.stat" to "usage_usec $cpu"), "worker-cumulative-lower-bound", retirement)

    @Test fun `interruption retains accepted pairs checkpoints and spent allowance while replacing the unfinished row`() {
        val id = job(); bind(id)
        val finished = store.execution.claim("s", token, "alloc-s", 1001)!!; commit(finished)
        val lost = store.execution.claim("s", token, "alloc-s", 1030)!!
        store.execution.resourceCheckpoint(lost.owner, checkpoint(30, 100), 1031)
        store.execution.resourceCheckpoint(lost.owner, checkpoint(40, 200, "provider-interruption"), 1040)
        assertEquals(Desired.STOP, store.execution.session("s")!!.desired)
        assertEquals("interrupted:provider-interruption", store.execution.reports(id).single().observation)
        assertEquals(200L, Store(file).execution.reports(id).single().resources!!.cpuUsec)
        assertEquals(40L, store.job(id)!!.runMs)
        assertTrue(store.job(id)!!.commands.filter { it.index in finished.indices }.all { it.status == Status.DONE })
        assertTrue(store.job(id)!!.commands.filter { it.index in lost.indices }.all { it.status == Status.QUEUED })
        assertEquals(1, store.execution.accepted(id).size)
        assertFailsWith<ExecutionFenced> { store.execution.renew(lost.owner, 1041) }
        assertFailsWith<ExecutionFenced> { store.execution.commit(lost.owner, result(lost), 1041) }
        store.execution.resourceCheckpoint(lost.owner, checkpoint(50, 250), 1050)
        store.execution.resourceCheckpoint(lost.owner, checkpoint(35, 150), 1051)
        val resources = Store(file).execution.reports(id).single().resources!!
        assertEquals(250L, resources.cpuUsec); assertEquals("provider-interruption", resources.retirement)
        assertEquals(40L, store.job(id)!!.runMs, "late evidence must not restart the charged clock")
        bind(id, "replacement")
        val replacement = store.execution.claim("replacement", token, "alloc-replacement", 1060)!!
        assertEquals(lost.indices, replacement.indices)
    }

    @Test fun `resource evidence checks attempt token allocation budget expiry and superseded retirement`() {
        val id = job(); bind(id)
        val first = store.execution.claim("s", token, "alloc-s", 1001)!!; commit(first)
        val next = store.execution.claim("s", token, "alloc-s", 1030)!!
        assertFailsWith<ExecutionFenced> { store.execution.resourceCheckpoint(next.owner.copy(token = "wrong"), checkpoint(30, 100), 1031) }
        assertFailsWith<ExecutionFenced> { store.execution.resourceCheckpoint(next.owner.copy(allocation = "other"), checkpoint(30, 100), 1031) }
        val badBudget = checkpoint(30, 100).copy(budget = ResourceBudget(1000, 512))
        assertFailsWith<IllegalArgumentException> { store.execution.resourceCheckpoint(next.owner, badBudget, 1031) }
        assertFailsWith<IllegalArgumentException> { store.execution.resourceCheckpoint(first.owner, checkpoint(30, 100, "worker-shutdown"), 1031) }
        assertEquals(Desired.RUN, store.execution.session("s")!!.desired)
        store.execution.loseSession("s", "infrastructure:lost", 1040)
        assertFailsWith<ExecutionFenced> { store.execution.resourceCheckpoint(next.owner, checkpoint(40, 200), next.leaseUntil + 120001) }
        assertNull(store.execution.reports(id).single().resources)
    }

    @Test fun `pending preparation node hints reserve placement without granting claims or charging queue time`() {
        val spec = ExperimentSpec("pending-preparation")
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.execution.createSession("pending", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
        assertFalse(PreparationAdmission(store).allows(null, false, 1))
        store.execution.preparationNode("pending", "node")
        assertTrue(PreparationAdmission(store).allows(null, false, 1))
        assertNull(store.execution.session("pending")!!.allocation)
        assertNull(store.job(id)!!.runningSince)
        assertFailsWith<ExecutionFenced> { store.execution.claim("pending", token, "allocation", 1001) }
        store.execution.bind("pending", token, "allocation", "node", "release", 1002)
        store.execution.preparationNode("pending", "wrong-node")
        assertEquals("node", store.execution.session("pending")!!.node)
    }

    @Test fun `parallelism reports executing live claims separately from bound and unallocated reservations`() {
        val id = job(); bind(id)
        store.execution.createSession("pending", id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000)
        val claim = store.execution.claim("s", token, "alloc-s", 1100)!!
        assertEquals(JobParallelism(0, budget.parallel, budget.parallel), store.execution.parallelism(listOf(id), 1101)[id])
        store.execution.phase(claim.owner, "executing", 1102)
        assertEquals(JobParallelism(claim.parallel, budget.parallel, budget.parallel), store.execution.parallelism(listOf(id), 1103)[id])
        assertEquals(JobParallelism(0, budget.parallel, budget.parallel), store.execution.parallelism(listOf(id), 1100 + ExecutionStore.LEASE_MS)[id])
        store.execution.phase(claim.owner, "uploading", 1104)
        assertEquals(JobParallelism(0, budget.parallel, budget.parallel), store.execution.parallelism(listOf(id), 1105)[id])
        assertTrue(store.execution.loseUnallocatedSession("pending", "placement-native-capacity", 1106))
        assertEquals(JobParallelism(0, budget.parallel, 0), store.execution.parallelism(listOf(id), 1107)[id])
    }

    @Test fun `parallelism and runningNodes deduplicate session slots across concurrent named claims`() {
        val id = job(problems = 4)
        wide(id, name = "wide", slots = 5)
        val first = store.execution.claim("wide", token, "alloc-wide", 1100, claimId = name(1))!!
        val second = store.execution.claim("wide", token, "alloc-wide", 1101, claimId = name(2))!!
        store.execution.phase(first.owner, "executing", 1102)
        store.execution.phase(second.owner, "executing", 1103)

        assertEquals(
            JobParallelism(first.parallel + second.parallel, 5, 0),
            store.execution.parallelism(listOf(id), 1104)[id],
        )
        val node = store.execution.runningNodes(listOf(id), 1104).getValue(id).single()
        assertEquals(5, node.solveSlots)
        assertEquals(first.parallel + second.parallel, node.executing)
    }

    @Test fun `a session claims whole rows until they fill its case slots and a loss returns them all`() {
        val id = job(problems = 4)
        store.execution.createSession("wide", id, ExecutionClass.SOLVE, "release-1", ResourceBudget(4000, 2048, 3), token, "{}", 1000)
        store.execution.bind("wide", token, "alloc-wide", "node", "release-1", 1000)
        val claim = store.execution.claim("wide", token, "alloc-wide", 1001)!!
        // Paired arms run sequentially (1 slot per row): three slots take three whole rows (six cases), never a partial row.
        assertEquals(6, claim.indices.size)
        assertEquals(3, claim.parallel)
        val rows = store.plans.casePlan(id).filter { it.index in claim.indices }.map { it.problem }.distinct()
        assertEquals(3, rows.size)
        assertTrue(rows.all { problem -> store.plans.casePlan(id).count { it.problem == problem } == 2 })
        store.execution.loseSession("wide", "infrastructure:test", 1002)
        assertTrue(store.job(id)!!.commands.all { it.status == Status.QUEUED })
        bind(id, "next")
        val retry = store.execution.claim("next", token, "alloc-next", 1003)!!
        store.execution.phase(retry.owner, "uploading", 1004)
        assertTrue(store.execution.commit(retry.owner, result(retry), 1005))
    }

    private fun wide(id: Long, name: String = "wide", slots: Int = 5) {
        store.execution.createSession(name, id, ExecutionClass.SOLVE, "release-1", ResourceBudget(6000, 4096, slots), token, "{}", 1000)
        store.execution.bind(name, token, "alloc-$name", "node-$name", "release-1", 1000)
    }
    private fun name(n: Int) = n.toString(16).padStart(32, '0')
    private fun rowOf(id: Long, claim: IterationClaim): Set<Pair<Problem, Long?>> =
        store.plans.casePlan(id).filter { it.index in claim.indices }.map { it.problem to it.seed }.toSet()
    private fun assertWholeRows(id: Long, claim: IterationClaim) {
        val plan = store.plans.casePlan(id)
        val rows = rowOf(id, claim)
        assertEquals(plan.filter { (it.problem to it.seed) in rows }.map { it.index }.toSet(), claim.indices.toSet(), "every arm of a row, nothing else")
    }

    @Test fun `named claims run whole rows side by side and refill a freed slot before the others finish`() {
        val id = job(problems = 4); wide(id, slots = 2)
        val first = store.execution.claim("wide", token, "alloc-wide", 1001, claimId = name(1))!!
        // Unless simultaneousArms is set, each paired row runs its arms sequentially and holds 1 slot.
        assertEquals(name(1), first.claim); assertEquals(2, first.indices.size); assertEquals(1, first.parallel)
        assertWholeRows(id, first)
        assertEquals(first, store.execution.claim("wide", token, "alloc-wide", 1002, claimId = name(1)), "a retried name replays its attempt")
        val second = store.execution.claim("wide", token, "alloc-wide", 1003, claimId = name(2))!!
        assertEquals(2, second.indices.size); assertEquals(1, second.parallel)
        assertWholeRows(id, second)
        assertTrue(first.indices.intersect(second.indices.toSet()).isEmpty())
        // Both slots are held by the two in-flight rows: no third row is taken until one commits.
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1004, claimId = name(3)))
        assertEquals(4, store.job(id)!!.commands.count { it.host == null })
        commit(first, 1005)
        assertTrue(store.job(id)!!.commands.filter { it.index in second.indices }.all { it.status == Status.QUEUED && it.host?.text == "node-wide" })
        val third = store.execution.claim("wide", token, "alloc-wide", 1020, claimId = name(3))!!
        assertWholeRows(id, third)
        assertTrue(third.indices.intersect(second.indices.toSet() + first.indices).isEmpty())
        store.execution.phase(second.owner, "executing", 1021)
        store.execution.renew(second.owner, 1022)
        commit(third, 1023); commit(second, 1030)
        val fourth = store.execution.claim("wide", token, "alloc-wide", 1040, claimId = name(4))!!
        commit(fourth, 1041)
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1050, claimId = name(5)))
        assertEquals(4, store.execution.accepted(id).size)
        assertTrue(store.execution.accepted(id).all { (_, result) -> result.cases.size == 2 })
        assertTrue(store.job(id)!!.commands.all { it.status == Status.DONE && it.host?.text == "node-wide" })
    }

    @Test fun `an idle session takes a row wider than its slots while a busy one waits for room`() {
        val id = job(problems = 2); wide(id, slots = 1)
        val first = store.execution.claim("wide", token, "alloc-wide", 1001, claimId = name(1))!!
        assertEquals(2, first.indices.size); assertEquals(1, first.parallel)
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1002, claimId = name(2)))
        commit(first, 1003)
        assertNotNull(store.execution.claim("wide", token, "alloc-wide", 1020, claimId = name(2)))
    }

    @Test fun `simultaneous arms never start a row the free slots cannot hold`() {
        val id = job(problems = 2, simultaneousArms = true); wide(id, slots = 1)
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1001, claimId = name(1)), "an idle one-slot session waits")
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1002), "an unnamed claim waits too")
        assertTrue(store.job(id)!!.commands.all { it.host == null })
    }

    @Test fun `simultaneous arms take only whole rows that start together`() {
        val id = job(problems = 4, simultaneousArms = true); wide(id, slots = 3)
        // Two arms a row: three slots hold one row, never a second one that would wait for a slot.
        val claim = store.execution.claim("wide", token, "alloc-wide", 1001)!!
        assertWholeRows(id, claim)
        assertEquals(2, claim.indices.size); assertEquals(2, claim.parallel)
        commit(claim, 1002)
        val named = store.execution.claim("wide", token, "alloc-wide", 1003, claimId = name(1))!!
        assertEquals(2, named.indices.size); assertEquals(2, named.parallel)
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1004, claimId = name(2)), "one free slot holds no row")
    }

    @Test fun `an unnamed claim keeps one attempt a session and names are checked`() {
        val id = job(problems = 4); wide(id)
        val named = store.execution.claim("wide", token, "alloc-wide", 1001, claimId = name(1))!!
        assertEquals(named.copy(claim = null), store.execution.claim("wide", token, "alloc-wide", 1002), "an older worker replays what the session runs, in its reply shape")
        assertFailsWith<IllegalArgumentException> { store.execution.claim("wide", token, "alloc-wide", 1003, claimId = "not a name") }
        assertNull(store.execution.claim("wide", token, "alloc-wide", 1004, claimId = name(2), newRows = false))
        assertEquals(named, store.execution.claim("wide", token, "alloc-wide", 1005, claimId = name(1), newRows = false))
    }

    @ParameterizedTest @CsvSource("lost", "expired", "retired")
    fun `losing a worker gives every row it runs back whole and a replacement claims them complete`(how: String) {
        val id = job(problems = 4); wide(id, slots = 2)
        val done = store.execution.claim("wide", token, "alloc-wide", 1001, claimId = name(1))!!
        commit(done, 1002)
        val a = store.execution.claim("wide", token, "alloc-wide", 1010, claimId = name(2))!!
        val b = store.execution.claim("wide", token, "alloc-wide", 1011, claimId = name(3))!!
        store.execution.phase(a.owner, "executing", 1012)
        store.execution.caseStarted(a.owner, a.indices.first(), 1013)
        // Attempt b renews; a stops renewing, as a worker whose one lease lapses.
        when (how) {
            "lost" -> store.execution.loseSession("wide", "infrastructure:node-lost", 1020)
            "expired" -> { store.execution.renew(b.owner, 1050); store.execution.expire(a.leaseUntil) }
            else -> store.execution.resourceCheckpoint(b.owner, checkpoint(30, 100, "provider-interruption").copy(budget = ResourceBudget(6000, 4096, 2)), 1020)
        }
        assertEquals(Desired.STOP, store.execution.session("wide")!!.desired)
        for (claim in listOf(a, b)) {
            assertTrue(store.job(id)!!.commands.filter { it.index in claim.indices }.all { it.status == Status.QUEUED && it.host == null })
            assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner, 1060) }
            assertFailsWith<ExecutionFenced> { store.execution.commit(claim.owner, result(claim), 1060) }
        }
        assertTrue(store.job(id)!!.commands.filter { it.index in done.indices }.all { it.status == Status.DONE }, "an accepted row stays accepted")
        wide(id, "replacement", slots = 2)
        val retried = listOf(name(4), name(5), name(6)).mapNotNull { store.execution.claim("replacement", token, "alloc-replacement", a.leaseUntil + 1, claimId = it) }
        assertEquals(setOf(a.indices.toSet(), b.indices.toSet()), retried.map { it.indices.toSet() }.toSet(), "the same complete rows, never arms mixed across attempts")
        retried.forEach { commit(it, a.leaseUntil + 2) }
        assertEquals(3, store.execution.accepted(id).size)
        assertTrue(store.execution.accepted(id).all { (_, result) -> result.cases.size == 2 })
    }

    @Test fun `compiler admission limit survives restart without changing strict placement JSON`() {
        val spec = ExperimentSpec("compiler-admission")
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.execution.createSession("prep", id, ExecutionClass.PREPARE, "release", budget, token,
            """{"Meta":{"lab_preparation_slots":"3"}}""", 1000)
        assertEquals(3, Store(file).execution.placement("prep").preparationSlots)
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().executeQuery("SELECT placement FROM execution_sessions WHERE id = 'prep'").use { row ->
                assertTrue(row.next())
                assertFalse(row.getString(1).contains("preparationSlots"))
                assertEquals(SessionPlacement(), SessionPlacement.parse(row.getString(1)))
            }
        }
    }

    @ParameterizedTest
    @CsvSource("true,false", "false,false", "missing,false", "null,false", "malformed,false",
        "true,true", "false,true", "missing,true", "null,true", "malformed,true")
    fun `adapter resource projection follows the frozen session contract`(mode: String, legacy: Boolean) {
        val id = job()
        val manifest = when (mode) {
            "missing" -> """{"experiment":{"bench":{}}}"""
            "null" -> null
            "malformed" -> "incomplete historical manifest"
            else -> """{"experiment":{"bench":{"adapterResources":$mode}}}"""
        }
        store.execution.createSession("s", id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000, manifest)
        if (legacy) java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.prepareStatement("UPDATE execution_sessions SET manifest = ? WHERE id = 's'").use { statement ->
                statement.setString(1, manifest)
                statement.executeUpdate()
            }
            db.createStatement().use { it.executeUpdate("DELETE FROM execution_manifests WHERE session_id = 's'") }
        }

        assertEquals(mode == "true", store.execution.adapterResources("s"))
    }

    @Test fun `registration winning a placement replacement race preserves ownership`() {
        val id = job()
        bind(id)
        assertFalse(store.execution.loseUnallocatedSession("s", "placement-cpu-capacity", 1001))
        assertEquals(Desired.RUN, store.execution.session("s")!!.desired)
        assertNotNull(store.execution.claim("s", token, "alloc-s", 1002))
    }

    private val file = testDir("execution-state").resolve("lab.db")
    private val store = Store(file)
    private val token = ExecutionStore.token()
    private val budget = ResourceBudget(1500, 2048, 1)

    private fun job(problems: Int = 2, simultaneousArms: Boolean = false): Long {
        val spec = ExperimentSpec("ab", listOf(mapOf("suite" to "s")), grid = mapOf("x" to listOf("1", "2")), seeds = listOf(1), host = HostPlacement.AUTO,
            simultaneousArms = simultaneousArms)
        val id = store.create("ab", "main", emptyList(), experiment = spec)
        val cases = Experiments.cases(problems, 2, spec.seeds)
        store.plan(id, Experiments.arms(spec).map { PlannedArm(it, "sha") }, List(problems) { Problem("s", "p$it") }, cases, cases.map { "true" to 10L })
        return id
    }
    private fun bind(id: Long, name: String = "s", s: Store = store, at: Long = 1000): ExecutionSession {
        s.execution.createSession(name, id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", at)
        return s.execution.bind(name, token, "alloc-$name", "node-$name", "release-1", at)
    }
    private fun result(claim: IterationClaim, at: Long = 1010) = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, at, at + 10, "{}") })
    private fun commit(claim: IterationClaim, at: Long = 1010) {
        store.execution.phase(claim.owner, "uploading", at)
        store.execution.commit(claim.owner, result(claim, at), at + 10)
    }

    @Test fun `sessions of a job keep their repeated manifest parts once and read them back whole`() {
        val id = job()
        val spec = store.job(id)!!.experiment
        val arms = store.plans.arms(id).map { it.copy(sha = "d".repeat(40)) }
        val cases = store.plans.casePlan(id).map { WorkCase(it.index, arms.indexOfFirst { a -> a.arm.label == it.arm }, it.problem, it.seed, it.repeat, 60) }
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 0)), spec.repository, "d".repeat(40), "linux", "amd64", "test")
        fun manifest(session: String) = WorkManifest(session, "release-1", spec, arms, cases, listOf(bundle), ResourceBudget(8000, 8192))
        store.execution.createSession("first", id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest("first")))
        store.execution.createSession("second", id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1001,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest("second")))

        assertEquals(manifest("first"), store.execution.manifest("first"))
        assertEquals(manifest("second"), Store(file).execution.manifest("second"))
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().executeQuery("SELECT count(*) FROM manifest_parts").use { r -> r.next(); assertEquals(2, r.getInt(1), "cases and bundles, once for both sessions") }
            // As an earlier release kept it: the whole manifest in the row.
            db.prepareStatement("UPDATE execution_manifests SET manifest = ? WHERE session_id = 'first'").use {
                it.setString(1, kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), manifest("first"))); it.executeUpdate()
            }
        }
        var cursor: Long? = 0L
        while (cursor != null) cursor = store.executionMaintenance.splitManifests(cursor)
        assertEquals(manifest("first"), store.execution.manifest("first"))
        assertEquals(0, store.executionMaintenance.dropUnusedManifestParts(), "every part is still named")
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().execute("DELETE FROM execution_manifests") }
        assertEquals(2, store.executionMaintenance.dropUnusedManifestParts(), "parts go with the last manifest naming them")
    }

    @Test fun `an accepted preparation keeps its bundle part after every manifest naming it is gone`() {
        val id = job()
        val spec = store.job(id)!!.experiment
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 0)), spec.repository, "d".repeat(40), "linux", "amd64", "test")
        store.execution.createSession("prep", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
        store.execution.bind("prep", token, "allocation", "node", "release", 1000)
        val claim = store.execution.claim("prep", token, "allocation", 1100)!!
        store.execution.phase(claim.owner, "uploading", 1101)
        val preparation = PreparationResult(emptyList(), listOf(bundle))
        assertTrue(store.execution.commit(claim.owner, IterationResult(emptyList(), preparation = preparation), 1102))
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().execute("DELETE FROM execution_manifests") }

        assertEquals(0, store.executionMaintenance.dropUnusedManifestParts(), "the accepted preparation still names its bundles")
        assertEquals(listOf(bundle), Store(file).execution.acceptedPreparation(id)!!.bundles)

        // As releases with the dropped keep rule left it: the part gone. The rest of the preparation stays readable.
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().execute("DELETE FROM manifest_parts") }
        assertEquals(emptyList(), Store(file).execution.acceptedPreparation(id)!!.bundles)
    }

    @Test fun `lightweight manifest and preparation summaries skip large cases parts and cache immutable reads`() {
        val id = job(problems = 3, simultaneousArms = true)
        val spec = store.job(id)!!.experiment
        val arms = store.plans.arms(id).map { it.copy(sha = "d".repeat(40)) }
        val cases = store.plans.casePlan(id).map { WorkCase(it.index, arms.indexOfFirst { a -> a.arm.label == it.arm }, it.problem, it.seed, it.repeat, 60) }
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 0)), spec.repository, "d".repeat(40), "linux", "amd64", "test")
        val solveManifest = WorkManifest("solve-1", "release-1", spec, arms, cases, listOf(bundle), ResourceBudget(1500, 3584))
        store.execution.createSession("solve-1", id, ExecutionClass.SOLVE, "release-1", solveManifest.budget, token, "{}", 1000,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), solveManifest))

        // Delete the cases part from manifest_parts to prove manifestDemand / manifestSummary / isBenchSession / sessionBundle never read it.
        val casesSha = store.execution.manifestSummary("solve-1").casesPartRef!!
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.prepareStatement("DELETE FROM manifest_parts WHERE sha = ?").use { it.setString(1, casesSha); it.executeUpdate() }
        }
        val fresh = Store(file)
        assertEquals(solveManifest.budget to solveManifest.placementTags, fresh.execution.manifestDemand("solve-1"))
        assertEquals(spec.isBench, fresh.execution.isBenchSession("solve-1"))
        assertEquals(bundle, fresh.execution.sessionBundle("solve-1", bundle.sha256))
        assertEquals(3, fresh.plans.pendingRowCount(id))
        assertEquals(2, fresh.plans.maxRowWidth(id))

        // Commit a preparation with benchPlan resources and sharedInputs and verify summaries + sharedInputs match.
        val prepSession = "prep-1"
        val prepManifest = WorkManifest(prepSession, "release-1", spec, arms, emptyList(), listOf(bundle), ResourceBudget(2000, 4096), preparationTimeoutSec = 60)
        store.execution.createSession(prepSession, id, ExecutionClass.PREPARE, "release-1", prepManifest.budget, token, "{}", 1001,
            manifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(), prepManifest))
        store.execution.bind(prepSession, token, "alloc-prep", "node-prep", "release-1", 1002)
        val claim = store.execution.claim(prepSession, token, "alloc-prep", 1003)!!
        store.execution.phase(claim.owner, "uploading", 1004)
        val sharedInput = SharedInput(InputFile("s/p0.smt2", "e".repeat(64), 42), "input-blobs/${"e".repeat(64)}")
        val benchCase = com.eignex.lab.bench.BenchCase(
            id = "c0",
            resources = com.eignex.lab.bench.BenchResources(cpus = 2, memoryMiB = 4096, timeoutSeconds = 120, requiredTags = setOf("simd:avx2")),
        )
        val defaultBenchCase = com.eignex.lab.bench.BenchCase(id = "c1")
        val prep = PreparationResult(
            selections = emptyList(),
            bundles = listOf(bundle),
            artifacts = mapOf("preparation/${bundle.commit}.zip" to bundle.sha256),
            sharedInputs = listOf(sharedInput),
            benchPlan = com.eignex.lab.bench.BenchPlan(listOf(benchCase, defaultBenchCase)),
        )
        assertTrue(store.execution.commit(claim.owner, IterationResult(emptyList(), artifacts = prep.artifacts, preparation = prep), 1005))

        val summaries = fresh.execution.acceptedPreparationSummaries(id)
        assertEquals(1, summaries.size)
        assertEquals(ExecutionStore.PREPARATION, summaries.single().iteration)
        assertEquals(listOf(bundle.commit), summaries.single().bundles.map { it.commit })
        assertEquals(BenchCases.resources(prep.benchPlan!!), summaries.single().caseResources)
        assertEquals(prep.artifacts, summaries.single().artifacts)
        assertEquals(listOf(sharedInput), fresh.execution.acceptedPreparationSharedInputs(id))
        // Repeated read returns the cached list identity so SharedInputs.view can reuse its cached digest key.
        assertTrue(fresh.execution.acceptedPreparationSharedInputs(id) === fresh.execution.acceptedPreparationSharedInputs(id))
    }

    @Test fun `part ref scanner handles escaped strings and ignores nested preparation keys`() {
        val sha = "a".repeat(64)
        val json = """{"note":"\"preparation\":{\"bundlesPartRef\":\"$sha\"}","cases":[],"preparation":{"selections":[{"note":"bundlesPartRef"}],"bundlesPartRef":"$sha"}}"""
        val spans = com.eignex.lab.store.findPreparationPartRefs(json)
        assertEquals(1, spans.size)
        assertEquals("bundles", spans.single().name)
        assertEquals(sha, spans.single().sha)
        val spliced = com.eignex.lab.store.splicePartRefs(json, spans, mapOf(sha to "[1,2]")) { _, _ -> "[]" }
        assertEquals(
            """{"note":"\"preparation\":{\"bundlesPartRef\":\"$sha\"}","cases":[],"preparation":{"selections":[{"note":"bundlesPartRef"}],"bundles":[1,2]}}""",
            spliced,
        )
    }

    @Test fun `done jobs lose their stopped sessions' manifests while failed jobs keep theirs for a retry`() {
        val done = job(); val failed = job()
        store.execution.createSession("done", done, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000, manifest = "{}")
        store.execution.createSession("failed", failed, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000, manifest = "{}")
        store.execution.loseSession("done", "test"); store.execution.loseSession("failed", "test")
        store.finish(done, Status.DONE); store.finish(failed, Status.FAILED, "boom")

        assertEquals(0, store.executionMaintenance.dropDoneManifests(doneBefore = 0))
        assertEquals(1, store.executionMaintenance.dropDoneManifests(doneBefore = Long.MAX_VALUE))
        assertEquals(0, store.executionMaintenance.dropDoneManifests(doneBefore = Long.MAX_VALUE))
        assertFailsWith<IllegalArgumentException> { store.execution.manifest("done") }
    }

    @Test fun `ended manifest pruning drops non-essential cancelled and failed manifests while keeping retry manifests`() {
        val cancelled = job(); val failed = job(); val keptJob = job()
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("f", "c".repeat(64), 1)), store.job(cancelled)!!.experiment.repository, "d".repeat(40), "linux", "amd64", "test")
        val reusable = listOf(ReusableBuild("e".repeat(64), bundle))
        val benchSpec = store.job(cancelled)!!.experiment.copy(bench = BenchSpec("bench.json"))
        val arm = PlannedArm(Arm("a", emptyMap()), bundle.commit)
        val prepManifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(),
            WorkManifest("prep-committed", "r1", benchSpec, listOf(arm), emptyList(), listOf(bundle), budget,
                schemaVersion = 9, preparationTimeoutSec = 60, reusableBuilds = reusable))
        store.execution.createSession("prep-committed", cancelled, ExecutionClass.PREPARE, "r1", budget, token, "{}", 1000, manifest = prepManifest)
        store.execution.bind("prep-committed", token, "alloc-p", "node-p", "r1", 1000)
        val claim = store.execution.claim("prep-committed", token, "alloc-p", 1001)!!
        store.execution.phase(claim.owner, "uploading", 1002)
        assertTrue(store.execution.commit(claim.owner, IterationResult(emptyList(), preparation = PreparationResult(emptyList(), listOf(bundle))), 1003))
        store.execution.createSession("solve-old", cancelled, ExecutionClass.SOLVE, "r1", budget, token, "{}", 1004, manifest = "{}")
        store.execution.loseSession("prep-committed", "stop"); store.execution.loseSession("solve-old", "stop")
        store.requestCancel(cancelled)

        // Verify reusableBuilds was deduplicated into manifest_parts and manifestSummary still reports hasReusableBuilds.
        assertTrue(store.execution.manifestSummary("prep-committed").hasReusableBuilds)
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.prepareStatement("SELECT manifest FROM execution_manifests WHERE session_id = 'prep-committed'").use { s ->
                s.executeQuery().use { r -> assertTrue(r.next()); assertContains(r.getString(1), "reusableBuildsPartRef") }
            }
        }

        val failedManifest = kotlinx.serialization.json.Json.encodeToString(WorkManifest.serializer(),
            WorkManifest("f-latest", "r1", benchSpec, listOf(arm), emptyList(), listOf(bundle), budget, preparationTimeoutSec = 60))
        store.execution.createSession("f-old", failed, ExecutionClass.PREPARE, "r1", budget, token, "{}", 1000, manifest = "{}")
        store.execution.loseSession("f-old", "stop")
        store.execution.createSession("f-latest", failed, ExecutionClass.PREPARE, "r1", budget, token, "{}", 1001, manifest = failedManifest)
        store.execution.loseSession("f-latest", "stop")
        store.finish(failed, Status.FAILED, "boom")

        assertEquals(2, store.executionMaintenance.dropEndedManifests(doneBefore = Long.MAX_VALUE, cancelledBefore = Long.MAX_VALUE, failedBefore = Long.MAX_VALUE))
        assertFailsWith<IllegalArgumentException> { store.execution.manifest("solve-old") }
        assertFailsWith<IllegalArgumentException> { store.execution.manifest("f-old") }
        // Both essential manifests survive.
        assertEquals(reusable, store.execution.manifest("prep-committed").reusableBuilds)
        assertEquals("f-latest", store.execution.manifest("f-latest").session)

        // Dead selections are dropped for ended jobs while kept for active preparation attempts.
        store.execution.createSession("active-prep", keptJob, ExecutionClass.PREPARE, "r1", budget, token, "{}", 1000, manifest = "{}")
        store.execution.bind("active-prep", token, "alloc-k", "node-k", "r1", 1000)
        val activeClaim = store.execution.claim("active-prep", token, "alloc-k", 1001)!!
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().execute("INSERT INTO execution_selections (job_id, generation, request_hash, selected) VALUES ($cancelled, 1, 'h1', '[]')")
            db.createStatement().execute("INSERT INTO execution_selections (job_id, generation, request_hash, selected) VALUES ($keptJob, ${activeClaim.owner.generation}, 'h2', '[]')")
            db.createStatement().execute("INSERT INTO execution_selections (job_id, generation, request_hash, selected) VALUES ($keptJob, ${activeClaim.owner.generation + 9}, 'h3', '[]')")
        }
        assertEquals(2, store.executionMaintenance.dropDeadSelections())
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().executeQuery("SELECT job_id, generation FROM execution_selections").use { r ->
                assertTrue(r.next())
                assertEquals(keptJob, r.getLong(1))
                assertEquals(activeClaim.owner.generation.toLong(), r.getLong(2))
                assertFalse(r.next())
            }
        }
    }

    @Test fun `a committed attempt keeps its metadata and digest, not its case records, and still fences a retry`() {
        val id = job(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1001)!!
        store.execution.phase(claim.owner, "uploading", 1010)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1010, 1020, """{"finalWitness":"${"x".repeat(1000)}"}""") },
            artifacts = mapOf("cases/0/out/record.json" to "a".repeat(64)))

        assertTrue(store.execution.commit(claim.owner, result, 1030))

        val kept = store.execution.accepted(id).single().second
        assertTrue(kept.cases.all { it.record == null }, "records live in cases, not in the attempt")
        assertEquals(result.artifacts, kept.artifacts)
        assertEquals(result.cases.map { it.index to it.exitCode }, kept.cases.map { it.index to it.exitCode })
        assertTrue(store.plans.cases(id).filter { it.index in claim.indices }.all { it.record.toString().contains("finalWitness") })
        val restarted = Store(file)
        assertTrue(restarted.execution.commit(claim.owner, result, 1031), "an identical retry is acknowledged")
        val different = result.copy(cases = result.cases.map { it.copy(record = "{}") })
        assertFailsWith<ExecutionFenced> { restarted.execution.commit(claim.owner, different, 1032) }
        assertFailsWith<ExecutionFenced> { restarted.execution.authorizeCommit(claim.owner, different, 1032) }
    }

    @Test fun `results committed before slimming are slimmed in batches and keep fencing retries`() {
        val id = job(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1001)!!
        store.execution.phase(claim.owner, "uploading", 1010)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 0, 1010, 1020, """{"stats":{"n":1}}""") })
        store.execution.commit(claim.owner, result, 1030)
        // As an earlier release kept it: the whole result and no digest.
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.prepareStatement("UPDATE iteration_attempts SET result = ?, result_sha256 = NULL WHERE job_id = ?").use {
                it.setString(1, kotlinx.serialization.json.Json.encodeToString(IterationResult.serializer(), result)); it.setLong(2, id); it.executeUpdate()
            }
        }
        assertEquals(result, store.execution.accepted(id).single().second)

        var cursor: Long? = 0L; var batches = 0
        while (cursor != null) { cursor = store.executionMaintenance.slimAcceptedResults(cursor, batch = 1); if (cursor != null) batches++ }

        assertEquals(1, batches)
        assertEquals(ExecutionStore.slim(result), store.execution.accepted(id).single().second)
        assertTrue(store.execution.commit(claim.owner, result, 1031), "the original result still matches by digest")
        assertFailsWith<ExecutionFenced> { store.execution.commit(claim.owner, ExecutionStore.slim(result), 1032) }
        assertNull(store.executionMaintenance.slimAcceptedResults(0L), "nothing is left to slim")
    }

    @Test fun `coordinator record metadata preserves the accepted manifest for acknowledgement retries`() {
        val id = job(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1001)!!
        store.execution.phase(claim.owner, "uploading", 1010)
        val result = result(claim)
        val projected = """{"coordinator":true}"""

        store.execution.commit(claim.owner, result, 1020, projectRecord = { projected })
        val restarted = Store(file)
        restarted.execution.authorizeCommit(claim.owner, result, 1021)

        assertTrue(restarted.execution.commit(claim.owner, result, 1021))
        assertEquals(ExecutionStore.slim(result), restarted.execution.accepted(id).single().second)
        assertTrue(restarted.plans.cases(id).filter { it.index in claim.indices }.all {
            it.record.toString() == projected
        })
    }

    private fun profile(): Long {
        val spec = ExperimentSpec("profile", profile = ProfileMain(main = "com.eignex.Main", runTimeoutSec = 1, classpath = listOf("tools/lib/*")))
        val id = store.create("profile", "main", emptyList(), experiment = spec)
        val cases = Experiments.cases(1, 1, emptyList())
        store.plan(id, Experiments.arms(spec).map { PlannedArm(it, "sha") }, listOf(Experiments.profileProblem(spec)), cases, cases.map { "true" to 720L })
        return id
    }

    private fun bench(timeout: Long? = 1): Long {
        val spec = ExperimentSpec("bench", bench = BenchSpec("bench.json", runTimeoutSec = timeout))
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        val cases = Experiments.cases(1, 1, emptyList())
        store.plan(id, Experiments.arms(spec).map { PlannedArm(it, "sha") }, listOf(Problem("bench", "p")), cases, cases.map { "true" to 720L })
        return id
    }

    @Test fun `bench deadline receipt retains partial output and survives acknowledgement retry`() {
        val id = bench(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1100)!!
        assertEquals(900L, store.execution.remainingRunMs("s", 1100))
        store.execution.phase(claim.owner, "uploading", 1700)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 124, 1100, 1700, "{}") },
            artifacts = mapOf("cases/0/out/solve.log" to "a".repeat(64)), runTimedOut = true)
        assertTrue(store.execution.commit(claim.owner, result, 1800))
        val restarted = Store(file)
        assertTrue(restarted.execution.commit(claim.owner, result, 1801))
        assertEquals(Status.FAILED, restarted.job(id)!!.status)
        assertEquals(ExecutionStore.slim(result), restarted.execution.accepted(id).single().second)
        assertTrue(restarted.execution.sessions(id).all { it.desired == Desired.STOP })
    }

    @Test fun `worker deadline diagnostics apply the deadline fence before the next reconciliation`() {
        val id = bench(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1100)!!
        store.execution.phase(claim.owner, "uploading", 1200)
        assertFailsWith<ExecutionFenced> { store.execution.authorizeDeadlineDiagnostics(claim.owner, 1500) }
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        assertEquals(id to claim.indices, store.execution.authorizeDeadlineDiagnostics(claim.owner, 2000))
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertTrue(store.execution.accepted(id).isEmpty())
        assertTrue(store.plans.cases(id).all { it.record == null })
        assertFailsWith<ExecutionFenced> { store.execution.renew(claim.owner, 2001) }
        assertFailsWith<ExecutionFenced> { store.execution.authorizeDeadlineDiagnostics(claim.owner, 122001) }
    }

    @Test fun `bench deadline survives replacement and cannot be reported without an allowance`() {
        val id = bench(); bind(id)
        store.execution.claim("s", token, "alloc-s", 1100)!!
        store.execution.loseSession("s", "infrastructure:lost", 1300)
        bind(id, "replacement", at = 1300)
        assertEquals(200L, Store(file).execution.remainingRunMs("replacement", 1800))
        store.execution.expireRunDeadlines(2000)
        assertEquals(Status.FAILED, store.job(id)!!.status)
        // A manual retry grants the whole-run limit afresh, while the job keeps its full run time as cost.
        val spent = store.job(id)!!.runMs
        assertTrue(spent > 0 && store.retry(id))
        assertEquals(spent, store.job(id)!!.runMs)
        assertEquals(0L, store.job(id)!!.deadlineElapsedMs(3000))
        store.execution.expireRunDeadlines(3000)
        assertEquals(Status.QUEUED, store.job(id)!!.status)
        val unlimited = bench(null); bind(unlimited, "unlimited")
        val claim = store.execution.claim("unlimited", token, "alloc-unlimited", 1100)!!
        store.execution.phase(claim.owner, "uploading", 1700)
        assertFailsWith<IllegalArgumentException> { store.execution.commit(claim.owner, result(claim).copy(runTimedOut = true), 1800) }
    }

    @Test fun `preparation has fenced ownership before a plan and survives coordinator restart`() {
        val spec = ExperimentSpec("prepare")
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.execution.createSession("prep", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
        store.execution.bind("prep", token, "allocation", "node", "release", 1000)
        val first = store.execution.claim("prep", token, "allocation", 1100)!!
        assertTrue(first.indices.isEmpty())
        assertEquals(first, Store(file).execution.claim("prep", token, "allocation", 1101))
        store.execution.loseSession("prep", "infrastructure:spot", 1200)
        store.execution.createSession("replacement", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1200)
        store.execution.bind("replacement", token, "allocation-2", "node-2", "release", 1200)
        val next = store.execution.claim("replacement", token, "allocation-2", 1300)!!
        assertEquals(2, next.owner.generation)
        assertFailsWith<ExecutionFenced> { store.execution.renew(first.owner, 1301) }
        store.execution.phase(next.owner, "uploading", 1301)
        val result = IterationResult(emptyList(), preparation = PreparationResult(emptyList(), emptyList()))
        assertTrue(store.execution.commit(next.owner, result, 1302))
        val restarted = Store(file)
        assertEquals(ExecutionStore.slim(result), restarted.execution.accepted(id).single().second)
        assertTrue(restarted.execution.commit(next.owner, result, 1303))
        assertNull(restarted.execution.claim("replacement", token, "allocation-2", 1304))
        assertFalse(restarted.job(id)!!.setupDone)
    }

    @Test fun `preparation progress survives restart fences stale owners and rejects updates after upload`() {
        val spec = ExperimentSpec("prepare-progress")
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.execution.createSession("prep", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
        store.execution.bind("prep", token, "allocation", "node", "release", 1000)
        val claim = store.execution.claim("prep", token, "allocation", 1100)!!
        store.execution.phase(claim.owner, "preparing", 1101)
        val progress = PreparationProgress("compilation", 500, 200, mapOf("checkout" to 300, "compilation" to 200),
            mapOf("build" to PreparationCacheEvent("hit", "verified-local", verificationMs = 120, waitingMs = 30)))
        store.execution.preparationProgress(claim.owner, progress, 1600)
        store.execution.preparationProgress(claim.owner, progress.copy(elapsedMs = 400, caches = emptyMap()), 1601)
        val report = Store(file).execution.reports(id).single()
        assertEquals(PreparationStatus(progress, 1600), report.preparation)
        assertTrue(executionPage(id, listOf(report)).contains("Compiling"))
        assertTrue(preparationDetails(report).contains("Build: latest hit (verified local entry), verification 0.12 s, waiting 0.03 s"))
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().executeQuery("SELECT preparation_progress, preparation_caches FROM iteration_attempts WHERE session_id = 'prep'").use { row ->
                assertTrue(row.next())
                // An older binary has no cache field and strict-decodes this column.
                assertFalse(row.getString(1).contains("caches"))
                assertTrue(row.getString(2).contains("verified-local"))
            }
        }
        assertTrue(preparationDetails(report, 1700).contains("0.30 s in phase"))
        assertTrue(preparationDetails(report, 8000).contains("last update"))
        store.execution.phase(claim.owner, "uploading", 1700)
        assertFailsWith<IllegalArgumentException> { store.execution.preparationProgress(claim.owner, progress, 1701) }
        store.execution.loseSession("prep", "infrastructure:lost", 1800)
        assertFailsWith<ExecutionFenced> { store.execution.preparationProgress(claim.owner, progress, 1801) }
    }

    @Test fun `bounded preparation evidence survives failure without authorizing stale or mismatched writers`() {
        val spec = ExperimentSpec("prepare-diagnostics")
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        store.execution.createSession("prep", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
        store.execution.bind("prep", token, "allocation", "node", "release", 1000)
        val claim = store.execution.claim("prep", token, "allocation", 1100)!!
        store.execution.phase(claim.owner, "preparing", 1101)
        val diagnostic = PreparationDiagnostics(500, "compilation", budget, "advisory-native", null, null, emptyMap(),
            1000, 2000, 2, PreparationBuildDiagnostic(3, "compiler output", "compile failure"), sequence = 2)
        store.execution.preparationDiagnostics(claim.owner, diagnostic, 1600)
        store.execution.preparationDiagnostics(claim.owner, diagnostic.copy(elapsedMs = 400), 1601)
        store.execution.preparationDiagnostics(claim.owner, diagnostic.copy(build = null, sequence = 1), 1602)
        assertEquals(diagnostic, Store(file).execution.reports(id).single().preparation!!.diagnostics)
        assertFailsWith<ExecutionFenced> { store.execution.preparationDiagnostics(claim.owner.copy(generation = 2), diagnostic, 1602) }
        assertFailsWith<ExecutionFenced> { store.execution.preparationDiagnostics(claim.owner.copy(token = "wrong"), diagnostic, 1602) }
        assertFailsWith<ExecutionFenced> { store.execution.preparationDiagnostics(claim.owner.copy(allocation = "wrong"), diagnostic, 1602) }
        assertFailsWith<IllegalArgumentException> { store.execution.preparationDiagnostics(claim.owner, diagnostic.copy(budget = budget.copy(memoryMiB = 4096)), 1602) }
        assertFailsWith<ExecutionFenced> { store.execution.preparationDiagnostics(claim.owner, diagnostic, 1100 + ExecutionStore.LEASE_MS) }
        store.execution.phase(claim.owner, "uploading", 1650)
        assertFailsWith<IllegalArgumentException> { store.execution.preparationDiagnostics(claim.owner, diagnostic, 1651) }
        store.execution.loseSession("prep", "infrastructure:lost", 1700)
        assertFailsWith<ExecutionFenced> { store.execution.preparationDiagnostics(claim.owner, diagnostic.copy(elapsedMs = 600), 1701) }
        assertEquals(diagnostic, Store(file).execution.reports(id).single().preparation!!.diagnostics)
        assertEquals(emptyList(), store.execution.accepted(id))
        assertFailsWith<IllegalArgumentException> { diagnostic.copy(uploads = List(17) { PreparationUploadDiagnostic("a".repeat(64), "GET", 503, null, 0, 0, 10) }) }
        assertFailsWith<IllegalArgumentException> { PreparationBuildDiagnostic(stdout = "x".repeat(4097)) }
    }

    @Test fun `profile allowance survives replacement and expires without another infrastructure retry`() {
        val id = profile(); bind(id, "first")
        val first = store.execution.claim("first", token, "alloc-first", 1100)!!
        assertEquals(800, store.execution.remainingRunMs("first", 1200))
        store.execution.loseSession("first", "infrastructure:lost", 1300)
        bind(id, "second", at = 1300)
        assertEquals(200, Store(file).execution.remainingRunMs("second", 1800))
        store.execution.claim("second", token, "alloc-second", 1800)!!
        assertFailsWith<ExecutionFenced> { store.execution.runTimedOut(first.owner, 1801) }
        store.execution.expireRunDeadlines(1999)
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        store.execution.expireRunDeadlines(2000)
        assertEquals(Status.FAILED, Store(file).job(id)!!.status)
        assertEquals(RunDeadlineExceeded.ERROR, store.job(id)!!.error)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        assertEquals(1, store.execution.failureCount(id))
    }

    @Test fun `gracefully timed out profile retains its accepted result and failure across acknowledgement retry`() {
        val id = profile(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1100)!!
        store.execution.phase(claim.owner, "uploading", 1700)
        val result = IterationResult(claim.indices.map { ExecutionCaseResult(it, 124, 1100, 1700) }, runTimedOut = true)
        assertTrue(store.execution.commit(claim.owner, result, 1800))
        assertTrue(Store(file).execution.commit(claim.owner, result, 1801))
        assertEquals(Status.FAILED, store.job(id)!!.status)
        assertEquals(1, store.execution.accepted(id).size)
        assertEquals(Status.FAILED, store.job(id)!!.commands.single().status)
        assertEquals(listOf(id), store.execution.pendingProjectionJobs())
        // Routine scans skip jobs that ended before their window; the full scan still finds them.
        assertEquals(listOf(id), store.execution.pendingProjectionJobs(endedSince = 1800))
        assertEquals(emptyList(), store.execution.pendingProjectionJobs(endedSince = 1801))
        assertTrue(store.retry(id))
        store.execution.expireRunDeadlines(1802)
        assertEquals(Status.QUEUED, store.job(id)!!.status)
        assertEquals(ExecutionStore.slim(result), store.execution.accepted(id).single().second)
        val spent = store.job(id)!!.runMs
        store.execution.createSession("retried", id, ExecutionClass.SOLVE, "release", budget, token, "{}", 3000)
        store.execution.bind("retried", token, "retried-allocation", "node", "release", 3000)
        assertEquals(800L, Store(file).execution.remainingRunMs("retried", 3200))
        assertEquals(spent, store.job(id)!!.runMs)
        store.execution.expireRunDeadlines(4000)
        assertEquals(Status.FAILED, store.job(id)!!.status)
    }

    @Test fun `expired profile rejects acceptance before the next coordinator reconciliation`() {
        val id = profile(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1100)!!
        store.execution.phase(claim.owner, "uploading", 1700)
        assertFailsWith<RunDeadlineExceeded> { store.execution.commit(claim.owner, result(claim), 2000) }
        assertTrue(store.execution.accepted(id).isEmpty())
        assertNull(store.execution.claim("s", token, "alloc-s", 2000))
        assertEquals(Status.FAILED, store.job(id)!!.status)
    }

    @Test fun `source build failure stops siblings once and a fenced generation cannot fail replacement work`() {
        val id = job(); bind(id, "a"); bind(id, "b")
        val lost = store.execution.claim("a", token, "alloc-a", 1001)!!
        store.execution.loseSession("a", "revoked", 1002)
        val replacement = store.execution.claim("b", token, "alloc-b", 1003)!!
        assertFailsWith<ExecutionFenced> { store.execution.rejectBuild(lost.owner, "compile failed", 1004) }
        assertEquals(Status.RUNNING, store.job(id)!!.status)
        store.execution.rejectBuild(replacement.owner, "compile failed", 1005)
        store.execution.rejectBuild(replacement.owner, "compile failed", 1006) // Lost failure acknowledgement.
        assertEquals(Status.FAILED, Store(file).job(id)!!.status)
        assertEquals("source-build: compile failed", store.job(id)!!.error)
        assertTrue(store.execution.sessions(id).all { it.desired == Desired.STOP })
        assertEquals(0, store.execution.accepted(id).size)
    }

    @Test fun `ambiguous submission and claim reuse stable identities without storing bearer token`() {
        val id = job(); val session = bind(id)
        assertEquals(session, store.execution.createSession("s", id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1002))
        assertEquals(1, store.execution.intents().size)
        val first = store.execution.claim("s", token, "alloc-s", 1001)
        assertEquals(first, Store(file).execution.claim("s", token, "alloc-s", 1002))
        assertFailsWith<ExecutionFenced> { store.execution.bind("s", token, "other", "node-s", "release-1") }
        assertFailsWith<ExecutionFenced> { store.execution.claim("s", "x".repeat(64), "alloc-s", 1002) }
    }

    @Test fun `separate processes claim distinct complete paired iterations`() {
        val id = job(); bind(id, "a"); val second = Store(file); bind(id, "b", second)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val claims = pool.invokeAll(listOf(Callable { store.execution.claim("a", token, "alloc-a", 1001)!! }, Callable { second.execution.claim("b", token, "alloc-b", 1001)!! })).map { it.get() }
            assertEquals(listOf(2, 2), claims.map { it.indices.size })
            assertEquals((0..3).toSet(), claims.flatMap { it.indices }.toSet())
            assertEquals(2, claims.map { it.owner.iteration }.distinct().size)
        } finally { pool.shutdownNow() }
    }

    @Test fun `lost session fences old generation and retains finished iterations`() {
        val id = job(); bind(id)
        val finished = store.execution.claim("s", token, "alloc-s", 1001)!!; commit(finished)
        val lost = store.execution.claim("s", token, "alloc-s", 1030)!!
        store.execution.phase(lost.owner, "executing", 1031)
        store.execution.loseSession("s", "spot", 1040)
        bind(id, "replacement")
        val replacement = store.execution.claim("replacement", token, "alloc-replacement", 1050)!!
        assertEquals(lost.indices, replacement.indices); assertEquals(lost.owner.generation + 1, replacement.owner.generation)
        assertFailsWith<ExecutionFenced> { store.execution.renew(lost.owner, 1051) }
        assertFailsWith<ExecutionFenced> { store.execution.commit(lost.owner, result(lost), 1051) }
        assertTrue(store.job(id)!!.commands.filter { it.index in finished.indices }.all { it.status == Status.DONE })
        assertEquals(1, store.execution.intents().count { it.operation == IntentOp.STOP })
    }

    @Test fun `case comparison origins follow complete accepted rows across worker replacement`() {
        val id = job(); bind(id)
        assertTrue(store.plans.cases(id).all { it.origin == CaseOrigin(id, null) })
        val finished = store.execution.claim("s", token, "alloc-s", 1001)!!; commit(finished)
        val lost = store.execution.claim("s", token, "alloc-s", 1030)!!
        store.execution.loseSession("s", "spot", 1040)
        assertTrue(store.plans.cases(id).filter { it.index in lost.indices }.all { it.origin?.attempt == null })
        bind(id, "replacement")
        val replacement = store.execution.claim("replacement", token, "alloc-replacement", 1050)!!
        commit(replacement, 1060)

        val cases = store.plans.cases(id)
        val first = assertNotNull(cases.filter { it.index in finished.indices }.map { it.origin }.distinct().single())
        val second = assertNotNull(cases.filter { it.index in replacement.indices }.map { it.origin }.distinct().single())

        assertEquals(id, first.job)
        assertEquals(id, second.job)
        assertNotNull(first.attempt)
        assertNotNull(second.attempt)
        assertNotEquals(first, second)
        assertEquals(cases.map { it.origin }, Store(file).plans.scoringCases(id).map { it.origin })
    }

    @Test fun `lease expiry retires credential before fresh claims and repeated commit is accepted`() {
        val id = job(); bind(id)
        val done = store.execution.claim("s", token, "alloc-s", 1001)!!; commit(done)
        assertTrue(Store(file).execution.commit(done.owner, result(done), 999999))
        val lost = store.execution.claim("s", token, "alloc-s", 1030, 10)!!
        assertFailsWith<ExecutionFenced> { store.execution.renew(lost.owner, 1040) }
        assertFailsWith<ExecutionFenced> { store.execution.claim("s", token, "alloc-s", 1040) }
        store.execution.expire(1040)
        bind(id, "fresh")
        assertEquals(2, store.execution.claim("fresh", token, "alloc-fresh", 1041)!!.owner.generation)
    }

    @Test fun `cancel and upload serialize and cancellation cannot become success`() {
        val id = job(); bind(id)
        val claim = store.execution.claim("s", token, "alloc-s", 1001)!!
        store.execution.phase(claim.owner, "uploading", 1002)
        assertEquals(CancelOutcome.CANCELLED, Store(file).requestCancel(id))
        assertFailsWith<ExecutionFenced> { store.execution.commit(claim.owner, result(claim), 1003) }
        assertEquals(Status.CANCELLED, store.job(id)!!.status)
        assertTrue(store.job(id)!!.commands.all { it.status == Status.CANCELLED })
        assertEquals(setOf(IntentOp.SUBMIT, IntentOp.STOP), store.execution.intents().map { it.operation }.toSet())
    }

    @Test fun `several sessions preserve the per experiment per node case cap`() {
        val sharedId = job();
        for (name in listOf("same-a", "same-b")) {
            store.execution.createSession(name, sharedId, ExecutionClass.SOLVE, "release-1", budget, token, """{"Meta":{"lab_per_host_parallel":"1"}}""", 1000)
            store.execution.bind(name, token, "alloc-$name", "shared-node", "release-1", 1000)
        }
        val first = store.execution.claim("same-a", token, "alloc-same-a", 1001)!!
        assertEquals(1, first.parallel)
        assertNull(store.execution.claim("same-b", token, "alloc-same-b", 1002))
        store.execution.phase(first.owner, "uploading", 1003)
        store.execution.commit(first.owner, result(first), 1004)
        assertEquals(1, store.execution.claim("same-b", token, "alloc-same-b", 1005)!!.parallel)
    }

    @Test fun `same job can claim two CPU bounded workers on one node by default`() {
        val id = job()
        for (name in listOf("a", "b")) {
            store.execution.createSession(name, id, ExecutionClass.SOLVE, "release-1", budget, token, "{}", 1000)
            store.execution.bind(name, token, "alloc-$name", "shared", "release-1", 1000)
        }
        assertEquals(1, store.execution.claim("a", token, "alloc-a", 1001)!!.parallel)
        assertEquals(1, store.execution.claim("b", token, "alloc-b", 1002)!!.parallel)
    }

    @Test fun `preparation sharedInputs and sharedSourceInputs deduplicate into manifest_parts and migrate from inline rows`() {
        val id = job()
        val spec = store.job(id)!!.experiment
        val bundle = WorkerBundle("b".repeat(64), listOf(InputFile("fixture", "c".repeat(64), 1)), spec.repository, "d".repeat(40), "linux", "amd64", "test")
        val sharedInput = SharedInput(InputFile("s/p0.smt2", "e".repeat(64), 42), "input-blobs/${"e".repeat(64)}")
        val sourceInput = SharedInput(InputFile("src/a.txt", "f".repeat(64), 7), "input-blobs/${"f".repeat(64)}")
        store.execution.createSession("prep-split", id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
        store.execution.bind("prep-split", token, "alloc-p", "node-p", "release", 1000)
        val claim = store.execution.claim("prep-split", token, "alloc-p", 1100)!!
        store.execution.phase(claim.owner, "uploading", 1101)
        val prep = PreparationResult(
            selections = emptyList(),
            bundles = listOf(bundle),
            sharedInputs = listOf(sharedInput),
            sharedSourceInputs = listOf(sourceInput),
        )
        val committed = IterationResult(emptyList(), preparation = prep)
        assertTrue(store.execution.commit(claim.owner, committed, 1102))

        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.prepareStatement("SELECT result FROM iteration_attempts WHERE job_id = ? AND iteration_id = 'preparation'").use { s ->
                s.setLong(1, id)
                s.executeQuery().use { r ->
                    assertTrue(r.next())
                    val raw = r.getString(1)
                    assertContains(raw, "bundlesPartRef")
                    assertContains(raw, "sharedInputsPartRef")
                    assertContains(raw, "sharedSourceInputsPartRef")
                }
            }
            db.createStatement().executeQuery("SELECT count(*) FROM manifest_parts").use { r ->
                r.next()
                assertEquals(3, r.getInt(1))
            }
        }
        assertEquals(0, store.executionMaintenance.dropUnusedManifestParts())
        val fresh = Store(file)
        assertEquals(prep, fresh.execution.acceptedPreparation(id))
        assertEquals(listOf(sharedInput), fresh.execution.acceptedPreparationSharedInputs(id))

        // Simulate legacy inline preparation row and verify splitPreparationResults migrates it without write locks when unchanged.
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().execute("DELETE FROM manifest_parts")
            db.prepareStatement("UPDATE iteration_attempts SET result = ? WHERE job_id = ? AND iteration_id = 'preparation'").use { s ->
                s.setString(1, kotlinx.serialization.json.Json.encodeToString(IterationResult.serializer(), committed))
                s.setLong(2, id)
                s.executeUpdate()
            }
        }
        var cursor: Long? = 0L
        while (cursor != null) cursor = store.executionMaintenance.splitPreparationResults(cursor)
        assertEquals(0, store.executionMaintenance.dropUnusedManifestParts())
        assertEquals(prep, Store(file).execution.acceptedPreparation(id))
        assertEquals(listOf(sharedInput), Store(file).execution.acceptedPreparationSharedInputs(id))
    }

    @Test fun `done job result pruning runs in two stages, unpins bundles, preserves sharedInputs and replay targets, and skips held or un-ingested jobs`() {
        val spec = ExperimentSpec("bench-sweep", bench = BenchSpec("bench.json"))
        val bundleA = WorkerBundle("1".repeat(64), listOf(InputFile("bin/a", "2".repeat(64), 10)), spec.repository, "a".repeat(40), "linux", "amd64", "test")
        val bundleB = WorkerBundle("3".repeat(64), listOf(InputFile("bin/b", "4".repeat(64), 10)), spec.repository, "b".repeat(40), "linux", "amd64", "test")
        val sharedInput = SharedInput(InputFile("s/p0.smt2", "5".repeat(64), 42), "input-blobs/${"5".repeat(64)}")
        val sourceInput = SharedInput(InputFile("src/f.txt", "6".repeat(64), 5), "input-blobs/${"6".repeat(64)}")
        val benchCase = com.eignex.lab.bench.BenchCase(id = "c0")
        val benchPlan = com.eignex.lab.bench.BenchPlan(listOf(benchCase))
        val descriptor = com.eignex.lab.bench.BenchDescriptor("b", "b")

        fun createDoneJob(
            name: String,
            bundle: WorkerBundle,
            shared: List<SharedInput>,
            finishedAt: Long,
            ingest: Boolean = true,
            status: Status = Status.DONE,
            origin: JobOrigin? = null,
            sessionSuffix: String,
        ): Pair<Long, Pair<AttemptOwner, IterationResult>> {
            val id = store.create(name, "main", emptyList(), experiment = spec.copy(name = name), origin = origin ?: JobOrigin.Submitted(name))
            val problem = Problem("s", "p0", benchCase = benchCase)
            val arms = Experiments.arms(spec).map { PlannedArm(it, bundle.commit) }
            val cases = Experiments.cases(1, arms.size, emptyList())
            store.plan(id, arms, listOf(problem), cases, cases.map { "solver --long-command ${"x".repeat(200)}" to 60L })
            val prepSession = "prep-$sessionSuffix"
            store.execution.createSession(prepSession, id, ExecutionClass.PREPARE, "release", budget, token, "{}", 1000)
            store.execution.bind(prepSession, token, "alloc-p-$sessionSuffix", "node-p", "release", 1000)
            val prepClaim = store.execution.claim(prepSession, token, "alloc-p-$sessionSuffix", 1001)!!
            store.execution.phase(prepClaim.owner, "uploading", 1002)
            val prep = PreparationResult(
                selections = listOf(listOf(problem)),
                bundles = listOf(bundle),
                artifacts = mapOf("preparation/${bundle.commit}.zip" to bundle.sha256),
                sharedInputs = shared,
                benchPlan = benchPlan,
                benchDescriptor = descriptor,
                armPlans = mapOf(arms.single().arm.label to benchPlan),
                sharedSourceInputs = listOf(sourceInput),
            )
            assertTrue(store.execution.commit(prepClaim.owner, IterationResult(emptyList(), artifacts = prep.artifacts, preparation = prep), 1003))
            if (ingest) store.execution.markIngested(id, prepClaim.owner.iteration)
            store.execution.loseSession(prepSession, "prepared", 1004)

            val solveSession = "solve-$sessionSuffix"
            store.execution.createSession(solveSession, id, ExecutionClass.SOLVE, "release", budget, token, "{}", 1005)
            store.execution.bind(solveSession, token, "alloc-s-$sessionSuffix", "node-s", "release", 1005)
            val solveClaim = store.execution.claim(solveSession, token, "alloc-s-$sessionSuffix", 1006)!!
            store.execution.phase(solveClaim.owner, "uploading", 1007)
            val solveResult = IterationResult(
                cases = solveClaim.indices.map { ExecutionCaseResult(it, 0, 1006, 1008, """{"stats":{"n":1}}""", command = "solver ${"y".repeat(200)}") },
                artifacts = mapOf("cases/0/stdout" to "7".repeat(64)),
                regionalBlobs = mapOf("7".repeat(64) to 99L),
            )
            assertTrue(store.execution.commit(solveClaim.owner, solveResult, 1009))
            if (ingest) store.execution.markIngested(id, solveClaim.owner.iteration)
            store.execution.loseSession(solveSession, "done", 1010)
            store.finish(id, status, if (status == Status.FAILED) "boom" else null)
            java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
                db.prepareStatement("UPDATE jobs SET finished_at = ? WHERE id = ?").use { s ->
                    s.setLong(1, finishedAt); s.setLong(2, id); s.executeUpdate()
                }
            }
            return id to (solveClaim.owner to solveResult)
        }

        // Schedule with 3 finished bench runs using real `${schedule.name}@${sha.take(9)}` naming and JobOrigin.Scheduled:
        // the newest 2 must stay replay-protected via `jobs.series`, while the oldest (schedOld) may stage-2 prune.
        store.schedules.create("bench-sweep", "main", spec, 3600)
        val scheduledOrigin = JobOrigin.Scheduled("bench-sweep")
        val (schedOld, _) = createDoneJob("bench-sweep@111111111", bundleA, listOf(sharedInput), finishedAt = 10_000L, origin = scheduledOrigin, sessionSuffix = "s1")
        val (schedPrev, _) = createDoneJob("bench-sweep@222222222", bundleA, listOf(sharedInput), finishedAt = 20_000L, origin = scheduledOrigin, sessionSuffix = "s2")
        val (schedLatest, _) = createDoneJob("bench-sweep@333333333", bundleA, listOf(sharedInput), finishedAt = 30_000L, origin = scheduledOrigin, sessionSuffix = "s3")
        // Ordinary done job (with empty sharedInputs), held job, un-ingested job, and failed job.
        val (plainDone, plainSolve) = createDoneJob("ad-hoc", bundleB, emptyList(), finishedAt = 15_000L, sessionSuffix = "plain")
        val (heldDone, _) = createDoneJob("held-job", bundleB, listOf(sharedInput), finishedAt = 12_000L, sessionSuffix = "held")
        val hold = store.holds.take(heldDone, 60_000L)
        val (uningestedDone, _) = createDoneJob("uningested", bundleB, listOf(sharedInput), finishedAt = 11_000L, ingest = false, sessionSuffix = "uning")
        val (failedJob, _) = createDoneJob("failed-job", bundleB, listOf(sharedInput), finishedAt = 11_000L, status = Status.FAILED, sessionSuffix = "fail")

        // Stage 1 only (doneBefore = 100_000, artifactsBefore = null): prunes all 5 eligible ingested DONE jobs to stage 1.
        var stage1Jobs = 0
        while (true) {
            val n = store.executionMaintenance.pruneEndedResults(doneBefore = 100_000L, artifactsBefore = null, now = 100_000L)
            if (n == 0) break
            stage1Jobs += n
        }
        assertEquals(5, stage1Jobs)
        // Re-running stage 1 does nothing.
        assertEquals(0, store.executionMaintenance.pruneEndedResults(doneBefore = 100_000L, artifactsBefore = null, now = 100_000L))

        // Solve attempts lost `cases` but kept `artifacts` and `regionalBlobs` (alongside preparation artifacts).
        val expectedStage1Artifacts = mapOf(
            "cases/0/stdout" to "7".repeat(64),
            "preparation/${bundleB.commit}.zip" to bundleB.sha256,
        )
        assertEquals(expectedStage1Artifacts, store.execution.acceptedArtifacts(plainDone))
        assertEquals(mapOf("7".repeat(64) to 99L), store.execution.acceptedRegionalBlobs(plainDone))
        assertTrue(store.execution.accepted(plainDone, "0:none:0")!!.cases.isEmpty())
        // Non-replay job lost selections & benchPlan, kept bundles & artifacts.
        val plainPrepStage1 = store.execution.acceptedPreparation(plainDone)!!
        assertTrue(plainPrepStage1.selections.isEmpty())
        assertNull(plainPrepStage1.benchPlan)
        assertEquals(listOf(bundleB), plainPrepStage1.bundles)
        // Replay-protected schedule runs kept benchPlan, armPlans, benchDescriptor, sharedInputs.
        assertEquals(benchPlan, store.execution.acceptedPreparation(schedPrev)!!.benchPlan)
        assertEquals(benchPlan, store.execution.acceptedPreparation(schedLatest)!!.benchPlan)
        // Oldest schedule run (3rd) is NOT replay-protected and lost benchPlan.
        assertNull(store.execution.acceptedPreparation(schedOld)!!.benchPlan)
        // Un-ingested and FAILED jobs were untouched.
        assertEquals(1, store.execution.accepted(uningestedDone, "0:none:0")!!.cases.size)
        assertEquals(1, store.execution.accepted(failedJob, "0:none:0")!!.cases.size)

        // Stage 2 (artifactsBefore = 100_000): only schedOld and plainDone advance to stage 2 (heldDone is held, schedPrev/schedLatest replay-protected).
        val versionBeforeStage2 = store.execution.acceptedArtifactVersion(plainDone)
        var stage2Jobs = 0
        while (true) {
            val n = store.executionMaintenance.pruneEndedResults(doneBefore = 100_000L, artifactsBefore = 100_000L, now = 100_000L)
            if (n == 0) break
            stage2Jobs += n
        }
        assertEquals(2, stage2Jobs)
        assertEquals(0, store.executionMaintenance.pruneEndedResults(doneBefore = 100_000L, artifactsBefore = 100_000L, now = 100_000L))

        // plainDone solve and preparation (empty sharedInputs) are now NULL; version strictly increases so AcceptedArtifactFiles updates its cache; retry fencing & case records survive.
        val versionAfterStage2 = store.execution.acceptedArtifactVersion(plainDone)
        assertTrue(versionAfterStage2 > versionBeforeStage2, "expected version $versionAfterStage2 > $versionBeforeStage2")
        assertNull(store.execution.accepted(plainDone, "0:none:0"))
        assertNull(store.execution.acceptedPreparation(plainDone))
        assertTrue(store.execution.acceptedPreparations(plainDone).isEmpty())
        assertTrue(store.execution.acceptedPreparationSummaries(plainDone).isEmpty())
        assertTrue(store.execution.acceptedPreparationSharedInputs(plainDone).isEmpty())
        assertTrue(store.execution.commit(plainSolve.first, plainSolve.second, 200_000L), "retry digest still fences identically")
        assertFailsWith<ExecutionFenced> {
            store.execution.commit(plainSolve.first, plainSolve.second.copy(artifacts = emptyMap()), 200_001L)
        }
        assertEquals(1, store.plans.cases(plainDone).size)

        // schedOld dropped bundles & artifacts, kept sharedInputs via manifest_parts so recheck/CorpusRestore work.
        val schedOldPrep = store.execution.acceptedPreparation(schedOld)!!
        assertTrue(schedOldPrep.bundles.isEmpty())
        assertTrue(schedOldPrep.artifacts.isEmpty())
        assertEquals(listOf(sharedInput), schedOldPrep.sharedInputs)
        assertEquals(listOf(sharedInput), Store(file).execution.acceptedPreparationSharedInputs(schedOld))

        // Held job stayed at stage 1 until released, then advances to stage 2.
        assertEquals(expectedStage1Artifacts, store.execution.acceptedArtifacts(heldDone))
        store.holds.release(heldDone, hold.id)
        assertEquals(1, store.executionMaintenance.pruneEndedResults(doneBefore = 100_000L, artifactsBefore = 100_000L, now = 100_000L))
        assertTrue(store.execution.acceptedArtifacts(heldDone).isEmpty())
        assertEquals(listOf(sharedInput), Store(file).execution.acceptedPreparationSharedInputs(heldDone))

        // Once no kept job references bundleB (delete uningestedDone and failedJob), dropUnusedManifestParts drops bundleB!
        store.execution.intents().forEach { store.execution.acknowledge(it.id) }
        assertTrue(store.deleteJob(uningestedDone))
        assertTrue(store.deleteJob(failedJob))
        assertTrue(store.executionMaintenance.dropUnusedManifestParts() >= 1)
        java.sql.DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            val bundleBSha = ExecutionStore.digest(kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(WorkerBundle.serializer()), listOf(bundleB)))
            db.prepareStatement("SELECT 1 FROM manifest_parts WHERE sha = ?").use { s ->
                s.setString(1, bundleBSha)
                s.executeQuery().use { r -> assertFalse(r.next(), "bundleB must be unpinned and dropped from manifest_parts") }
            }
        }
        // sharedInput part is STILL retained because schedOld / heldDone / schedPrev / schedLatest reference it.
        assertEquals(listOf(sharedInput), Store(file).execution.acceptedPreparationSharedInputs(schedOld))
    }
}
