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

class WaitingTest {
    @Test fun `placement reports Nomad waiting and paused work without legacy pool configuration`() {
        val config = Config(dataDir = testDir("waiting"), minFreeBytes = 0)
        val store = Store(config.database)
        val id = store.create("queued", "main", emptyList(), experiment = ExperimentSpec("queued"))
        val report = Waiting.report(config.status, store, { null })
        assertContains(report.jobs.single().waiting!!, "Nomad")
        store.setPaused(id, true)
        assertContains(Waiting.report(config.status, store, { null }).jobs.single().waiting!!, "paused")
    }
    @Test fun `maintenance admission excludes ordinary jobs and resumes capture analysis`() {
        val config = Config(dataDir = testDir("analysis"))
        val store = Store(config.database)
        store.create("solve", "main", emptyList(), experiment = ExperimentSpec("solve"))
        assertNull(store.nextAnalysis())
        val spec = ExperimentSpec("analysis", analyze = AnalyzeSpec(1))
        val id = store.create(spec.name, "main", emptyList(), experiment = spec)
        assertEquals(id, store.nextAnalysis()!!.id)
        assertTrue(store.localBusy())
        assertEquals(id, store.nextAnalysis()!!.id)
    }

    @Test fun `placement lists active jobs by priority before status and reports update-pending local drain`() {
        val config = Config(dataDir = testDir("waiting-priority"), minFreeBytes = 0)
        val store = Store(config.database)
        val lowRunning = store.create("low", "main", emptyList(), priority = -2, experiment = ExperimentSpec("low", host = Experiments.LAB_HOST, priority = -2))
        val midRunning = store.create("mid-run", "main", emptyList(), priority = 0, experiment = ExperimentSpec("mid-run", host = Experiments.AUTO_HOST))
        val midQueued = store.create("mid-queued", "main", emptyList(), priority = 0, experiment = ExperimentSpec("mid-queued", host = Experiments.AUTO_HOST))
        val highWaiting = store.create("high-local", "main", emptyList(), priority = 101, experiment = ExperimentSpec("high-local", host = Experiments.LAB_HOST, priority = 101))
        val pausedHigh = store.create("paused-high", "main", emptyList(), priority = 200, experiment = ExperimentSpec("paused-high", host = Experiments.LAB_HOST, priority = 200))
        store.setPaused(pausedHigh, true)

        fun bind(job: Long, session: String, node: String) {
            val token = ExecutionStore.token()
            val payload = """{"Meta":{"lab_native_cpu_limit":"8000","lab_native_memory_limit":"16384"},"Constraints":[{"LTarget":"${'$'}{node.class}","RTarget":"lab-native"},{"LTarget":"${'$'}{attr.kernel.name}","RTarget":"darwin"}]}"""
            store.execution.createSession(session, job, ExecutionClass.SOLVE, "release", ResourceBudget(1000, 1024), token, payload)
            store.execution.bind(session, token, "alloc-$session", node, "release")
        }
        bind(lowRunning, "s-low", "native-1")
        bind(midRunning, "s-mid", "native-1")
        bind(highWaiting, "s-high", "native-1")
        store.execution.loseSession("s-high", "drained")

        java.nio.file.Files.createDirectories(config.nativeYield.parent)
        java.nio.file.Files.writeString(config.nativeYield, "update pending\n")

        val report = Waiting.report(config.status, store, { null })
        assertTrue(report.nativeUpdatePending)
        assertEquals(listOf(highWaiting, midRunning, midQueued, lowRunning, pausedHigh), report.jobs.map { it.id })
        assertContains(report.jobs.first().waiting!!, "draining for a lab update")
        assertContains(report.jobs.single { it.id == midQueued }.waiting!!, "Nomad")
    }
}
