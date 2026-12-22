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

import kotlin.test.*

class NativePriorityTest {
    private val store = Store(testDir("native-priority").resolve("lab.db"))
    private val priority = NativePriority(store)
    private val tags = setOf("local", "arch:arm64", "platform:mac")
    private fun job(name: String, value: Int = 0, host: HostPlacement = Experiments.AUTO_HOST, selector: NodeSelector? = null): Long =
        store.create(name, "main", emptyList(), priority = value,
            experiment = ExperimentSpec(name, problems = listOf(mapOf("suite" to "s")), host = host, nodeTags = selector))

    @Test fun `equal automatic jobs and equal pinned jobs do not preempt each other`() {
        val first = job("first")
        val second = job("second")
        assertTrue(priority.allows(first, tags)); assertTrue(priority.allows(second, tags))
        val pinned = job("sweep@a", host = Experiments.LAB_HOST)
        val other = job("sweep@b", host = Experiments.LAB_HOST)
        assertTrue(priority.allows(pinned, tags)); assertTrue(priority.allows(other, tags))
        assertFalse(priority.allows(first, tags), "pinned jobs retain preference over automatic work at equal priority")
    }

    @Test fun `priority edits in either direction affect the next native claim`() {
        val first = job("first")
        val second = job("second")
        store.setPriority(second, 1)
        assertFalse(priority.allows(first, tags)); assertTrue(priority.allows(second, tags))
        store.setPriority(second, -1)
        assertTrue(priority.allows(first, tags)); assertFalse(priority.allows(second, tags))
    }

    @Test fun `paused cancelled and finished jobs do not preempt`() {
        val current = job("current")
        val waiting = job("waiting", 1)
        store.setPaused(waiting, true)
        assertTrue(priority.allows(current, tags))
        store.setPaused(waiting, false)
        assertFalse(priority.allows(current, tags))
        store.requestCancel(waiting)
        assertTrue(priority.allows(current, tags))
        val finished = job("finished", 1)
        store.finish(finished, Status.DONE)
        assertTrue(priority.allows(current, tags))
    }

    @Test fun `cloud only jobs and incompatible tags do not preempt native work`() {
        val current = job("current")
        job("cloud", 1, host = Experiments.AWS_HOST)
        job("x86", 1, selector = NodeSelector(require = setOf("arch:x86_64")))
        job("exclude-local", 1, selector = NodeSelector(exclude = setOf("local")))
        assertTrue(priority.allows(current, tags))
        job("arm", 1, selector = NodeSelector(require = setOf("arch:arm64")))
        assertFalse(priority.allows(current, tags))
    }

    @Test fun `a prepared higher priority job with no unclaimed cases does not preempt`() {
        val current = job("current")
        val waiting = job("waiting", 1)
        val spec = store.job(waiting)!!.experiment!!
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        store.plan(waiting, arms, listOf(Problem("s", "p")), Experiments.cases(1, arms.size, spec.seeds), listOf("true" to 5L))
        store.setup(waiting, "a".repeat(40))
        assertFalse(priority.allows(current, tags))
        store.commandStarted(waiting, 0, "another-host")
        assertTrue(priority.allows(current, tags))
        store.commandFinished(waiting, 0, 0)
        assertTrue(priority.allows(current, tags), "pending result checks must not block native work")
    }

    @Test fun `higher priority submitted job still holds native priority while scaling whereas a scheduled sweep allows backfill`() {
        val low = job("low")
        fun prepareTwo(id: Long) {
            val spec = store.job(id)!!.experiment
            val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
            val problems = listOf(Problem("s", "p1"), Problem("s", "p2"))
            store.plan(id, arms, problems, Experiments.cases(2, arms.size, spec.seeds), listOf("true" to 5L, "true" to 5L))
            store.setup(id, "a".repeat(40))
        }
        fun startNativeSolve(id: Long, sessionId: String) {
            val budget = ResourceBudget(1500, 1024)
            val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), budget,
                listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
            store.execution.createSession(sessionId, id, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)
        }
        val submitted = job("high-submitted", 10)
        prepareTwo(submitted)
        startNativeSolve(submitted, "sub-1")
        assertFalse(priority.allows(low, tags), "submitted job with unclaimed cases can still add more native sessions")

        store.finish(submitted, Status.DONE)
        val sweep = job("klause-sweep@abc", 10, host = Experiments.LAB_HOST)
        prepareTwo(sweep)
        startNativeSolve(sweep, "sweep-1")
        assertTrue(priority.allows(low, tags), "scheduled sweep at its 1.5-vCPU session width lets lower-priority work backfill")
    }

    @Test fun `submitted job releases native priority once parallel session or CPU admission limits prevent another session`() {
        val low = job("low")
        val high = job("high-capped", 10)
        val spec = store.job(high)!!.experiment
        val arms = Experiments.arms(spec).map { PlannedArm(it, "a".repeat(40)) }
        val problems = listOf(Problem("s", "p1"), Problem("s", "p2"), Problem("s", "p3"))
        store.plan(high, arms, problems, Experiments.cases(3, arms.size, spec.seeds), List(3) { "true" to 5L })
        store.setup(high, "a".repeat(40))
        val budget = ResourceBudget(1500, 1024, 1)
        val payload = NomadBatchJob("fixture", NomadPlatform.MAC, "native", NomadCpuCapacity(28000, 8), budget,
            listOf("/release/bin/eignex-lab", "worker"), nativeCapacity = ResourceBudget(8000, 16384)).render().toString()
        store.execution.createSession("high-1", high, ExecutionClass.SOLVE, "release", budget, ExecutionStore.token(), payload)

        assertFalse(NativePriority(store, nativeMaxParallel = 2, maxVcpusPerJob = 16, maxSessionsPerJob = 4).allows(low, tags),
            "still room for another native session under all limits")
        assertTrue(NativePriority(store, nativeMaxParallel = 1, maxVcpusPerJob = 16, maxSessionsPerJob = 4).allows(low, tags),
            "LAB_MAX_PARALLEL reached")
        assertTrue(NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, perHostParallel = 1, maxSessionsPerJob = 4).allows(low, tags),
            "perHostParallel reached")
        assertTrue(NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 16, maxSessionsPerJob = 1).allows(low, tags),
            "maxSessionsPerJob reached")
        assertTrue(NativePriority(store, nativeMaxParallel = 6, maxVcpusPerJob = 2, maxSessionsPerJob = 4).allows(low, tags),
            "remaining maxVcpusPerJob budget (500 mCPU) cannot fit another 1.5-vCPU session")
    }
}
