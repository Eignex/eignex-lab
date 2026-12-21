package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.execution.*
import com.eignex.lab.web.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.cli.*

import com.eignex.lab.bench.BenchCase
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RerunTest {
    private val sha = "a".repeat(40)
    private val workloads = listOf("first", "second").map { name ->
        BenchCase("$name/1/0", parameters = mapOf("seed" to "1"),
            attributes = mapOf("suite" to "fixture", "problem" to name, "comparisonKey" to "$name/1/0", "labInputDigest" to name, "seed" to "1"))
    }

    /** A bench job, [ended] or still queued, whose second workload failed when [failing]; it runs two arms of each. */
    private fun Store.ended(name: String, ended: Boolean = true, failing: Boolean = true): Long {
        val spec = ExperimentSpec(name, description = "fixture census", bench = BenchSpec("bench.json"), sessionVcpus = 3,
            configs = listOf(mapOf("label" to "before", "ref" to sha), mapOf("label" to "after", "ref" to sha)))
        val id = create(spec.name, sha, emptyList(), experiment = spec)
        plan(id, Experiments.arms(spec).map { PlannedArm(it, sha) }, workloads.map(BenchRuns::problem),
            Experiments.cases(workloads.size, 2, emptyList()), List(workloads.size * 2) { "true" to 1L })
        setup(id, sha)
        casePlan(id).forEach { case -> commandFinished(id, case.index, if (failing && case.problem.benchCase == workloads[1]) 66 else 0) }
        if (ended) finish(id, Status.DONE)
        return id
    }

    private fun Store.casePlan(id: Long) = plans.casePlan(id)

    /** A lab with a cloud pool, so automatic placement accepts ordinary jobs. */
    private fun lab(name: String): Config {
        val root = testDir(name)
        val queue = root.resolve("queue.json")
        writeWideExampleQueue(queue)
        return Config(dataDir = root, auth = Auth.Disabled, nomadQueueSettings = queue)
    }

    @Test fun `a rerun queues the failed workloads of an ended bench job as a new frozen job`() = testApplication {
        val config = lab("rerun api")
        val store = Store(config.database)
        application { api(config, store, HostReport("test", 4, "java")) }
        val original = store.ended("census~confirm@abc")

        val failed = client.post("/jobs/$original/rerun") { contentType(ContentType.Application.Json); setBody("""{"cases":[]}""") }
        assertEquals(HttpStatusCode.Created, failed.status, failed.bodyAsText())
        val rerun = store.active().single()
        assertEquals("census-rerun-$original", rerun.name)
        assertEquals(listOf(workloads[1]), rerun.experiment.work.bench!!.frozenCases)
        assertEquals(emptyMap(), rerun.experiment.work.bench!!.replayJobs)
        assertEquals(listOf(sha, sha), Experiments.arms(rerun.experiment).map { it.ref })
        assertFalse(rerun.experiment.confirm)
        assertContains(rerun.experiment.description, "Reruns 1 workload(s) of job $original. fixture census")
        assertEquals(Status.DONE, store.job(original)!!.status)

        val oneEach = store.casePlan(original).distinctBy { it.problem.benchCase }.map { it.index }
        val chosen = client.post("/jobs/$original/rerun") { contentType(ContentType.Application.Json); setBody("""{"cases":${oneEach + oneEach.first()}}""") }
        assertEquals(HttpStatusCode.Created, chosen.status, chosen.bodyAsText())
        assertEquals(workloads, store.active().single { it.id != rerun.id }.experiment.work.bench!!.frozenCases)
    }

    @Test fun `a rerun refuses unknown cases, running jobs and jobs without failures`() = testApplication {
        val config = lab("rerun refusals")
        val store = Store(config.database)
        application { api(config, store, HostReport("test", 4, "java")) }
        suspend fun rerun(id: Long, cases: String) =
            client.post("/jobs/$id/rerun") { contentType(ContentType.Application.Json); setBody("""{"cases":$cases}""") }

        val census = store.ended("census")
        assertEquals(HttpStatusCode.BadRequest, rerun(census, "[99]").status)
        assertEquals(HttpStatusCode.Conflict, rerun(store.ended("running", ended = false), "[]").status)
        assertEquals(HttpStatusCode.NotFound, rerun(census + 100, "[]").status)
        val clean = rerun(store.ended("clean", failing = false), "[]")
        assertEquals(HttpStatusCode.Conflict, clean.status)
        assertContains(clean.bodyAsText(), "has no failed cases")
    }
}
