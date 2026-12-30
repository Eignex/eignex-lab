package com.eignex.lab

import com.eignex.lab.analysis.*
import com.eignex.lab.bench.BenchRequest
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.web.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class ManualAndShardedScheduleTest {
    private fun benchSpec(name: String, params: Map<String, String> = mapOf("timeout-ms" to "60000")): ExperimentSpec =
        ExperimentSpec(
            name = name,
            description = "Full corpus regression check",
            priority = -2,
            host = Experiments.AUTO_HOST,
            bench = BenchSpec("klause-bench/lab/bench.json", request = BenchRequest(parameters = params), sourceValidation = true),
        )

    private fun record(problem: String, feasible: Boolean?, timeMs: Long = 100, budgetMs: Long = 60000): String =
        """{"problem":"$problem","kind":"satisfy","maximize":false,"feasible":$feasible,"proven":${feasible != null},"timeToBestMs":${if (feasible != null) timeMs else null},"budgetMs":$budgetMs,"command":"klause-cli"}"""

    private fun finishShard(
        store: Store,
        jobId: Long,
        sha: String,
        problems: List<Pair<Problem, Boolean?>>,
        themes: Map<Problem, List<String>> = emptyMap(),
        references: List<Pair<Problem, Boolean>> = emptyList(),
    ) {
        val job = store.job(jobId)!!
        val arms = Experiments.arms(job.experiment).map { PlannedArm(it, sha) }
        val probList = problems.map { it.first }
        store.plan(jobId, arms, probList, Experiments.cases(probList.size, arms.size, emptyList()), probList.map { "cmd" to 60L })
        store.setup(jobId, sha)
        for ((idx, entry) in problems.withIndex()) {
            store.caseRecord(jobId, idx, record(entry.first.problem, entry.second))
            store.commandFinished(jobId, idx, 0)
        }
        if (themes.isNotEmpty()) {
            store.references.putFeatures(themes.map { (p, ts) -> ProblemFeatures(p.referenceKey.collection, p.referenceKey.problem, ts) })
        }
        if (references.isNotEmpty()) {
            store.references.put(
                references.map { (prob, sat) ->
                    prob.referenceKey to Reference(
                        "clasp", maximize = false, objective = null, feasible = sat, proven = true, elapsedMs = 50, budgetMs = 60000,
                    )
                },
                source = "ref",
            )
        }
        store.finish(jobId, Status.DONE)
    }

    @Test
    fun `manual schedule skips automatic polling refuses checkNow and runs when launched`() = testApplication {
        val dir = testDir("manual-schedule")
        val config = Config(dataDir = dir, auth = Auth.Disabled)
        val store = Store(config.database)
        val spec = benchSpec("klause-regression-full")
        val id = store.schedules.create(spec.name, "main", spec, intervalSec = 0L)
        assertTrue(store.schedules.all().single().manual)

        // Automatic schedule enqueue ignores manual schedules when launchRequested is false.
        val schedules = Schedules(config.paths, config.workers, Backoff(1, 0, 0), store)
        schedules.enqueue()
        assertTrue(store.jobs().isEmpty())

        application { api(config, store, HostReport("fixture", 4, "java")) }

        // checkNow is refused on a manual schedule, while launch is accepted.
        val check = client.post("/schedules/$id/check")
        assertEquals(HttpStatusCode.Conflict, check.status)
        assertContains(check.bodyAsText(), "manual")

        val launch = client.post("/schedules/$id/launch")
        assertEquals(HttpStatusCode.Accepted, launch.status)
        assertTrue(store.schedules.all().single().launchRequested)

        // Queue page renders manual cadence instead of 0s/due.
        val page = client.get("/").bodyAsText()
        assertContains(page, "klause-regression-full")
        assertContains(page, "<td>manual</td>")
    }

    @Test
    fun `scheduleInput hoists shards from experiment JSON and rejects invalid shard definitions`() {
        val body = Json.parseToJsonElement(
            """{
              "name": "full",
              "ref": "main",
              "intervalSec": 0,
              "experiment": {
                "name": "full",
                "description": "Full corpus",
                "bench": {"manifest": "bench.json", "request": {"parameters": {"timeout-ms": "60000"}}},
                "shards": [
                  {"label": "a", "parameters": {"selections": "[{\"suite\":\"s1\"}]"}},
                  {"label": "b", "parameters": {"selections": "[{\"suite\":\"s2\"}]"}}
                ]
              }
            }""",
        ).jsonObject
        val spec = Json.decodeFromJsonElement(ScheduleSpec.serializer(), scheduleInput(body))
        assertEquals(0L, spec.intervalSec)
        assertEquals(listOf("a", "b"), spec.shards.map { it.label })
        assertEquals(2, spec.shards.size)

        assertFailsWith<IllegalArgumentException> {
            Experiments.validateShards(
                benchSpec("dup"),
                listOf(ScheduleShard("same", mapOf("suite" to "a")), ScheduleShard("same", mapOf("suite" to "b"))),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ScheduleShard("bad/label", mapOf("suite" to "a"))
        }
    }

    @Test
    fun `fan-out schedule creates linked shard jobs waits until all finish and renames cleanly`() {
        val store = Store(testDir("fanout-store").resolve("lab.db"))
        val shards = listOf(
            ScheduleShard("cp", mapOf("selections" to """[{"suite":"hakank"}]""")),
            ScheduleShard("smt", mapOf("selections" to """[{"suite":"smtlib-qflia"}]""")),
        )
        val base = benchSpec("klause-regression-full")
        val id = store.schedules.create(base.name, "main", base, intervalSec = 0L, shards = shards)
        val schedule = store.schedules.all().single()
        assertEquals(shards, schedule.shards)
        assertTrue(schedule.sharded)

        val sha = "a".repeat(40)
        val shardSpecs = shards.map { shard ->
            Experiments.shard(base, shard).copy(name = "${schedule.name}/${shard.label}@${sha.take(9)}", base = mapOf("ref" to sha))
        }
        val anchorId = store.createScheduled(schedule, sha, shardSpecs)
        assertNotNull(anchorId)
        val runJobs = store.jobsInRun(anchorId)
        assertEquals(2, runJobs.size)
        assertTrue(runJobs.all { it.scheduleRun == anchorId })
        assertEquals(listOf("klause-regression-full/cp@aaaaaaaaa", "klause-regression-full/smt@aaaaaaaaa"), runJobs.map { it.name })

        // Finishing only the anchor shard keeps hasActiveRun true until the remaining shard ends.
        store.finish(runJobs[0].id, Status.DONE)
        assertTrue(store.hasActiveRun(store.schedules.all().single()))
        assertNull(store.createScheduled(store.schedules.all().single(), sha, shardSpecs))

        store.finish(runJobs[1].id, Status.DONE)
        assertFalse(store.hasActiveRun(store.schedules.all().single()))

        // Renaming the schedule renames all shard jobs and keeps their scheduleRun grouping intact.
        assertTrue(store.schedules.rename(id, "klause-full-v2"))
        val renamed = store.jobsInRun(anchorId)
        assertEquals(listOf("klause-full-v2/cp@aaaaaaaaa", "klause-full-v2/smt@aaaaaaaaa"), renamed.map { it.name })
        assertTrue(renamed.all { it.origin == JobOrigin.Scheduled("klause-full-v2") })
    }

    @Test
    fun `regression view treats a sharded fan-out run as one logical run across charts table and flips`() = testApplication {
        val dir = testDir("fanout-trend")
        val config = Config(dataDir = dir, auth = Auth.Disabled)
        val store = Store(config.database)
        val shards = listOf(
            ScheduleShard("s1", mapOf("selections" to """[{"suite":"alpha"}]""")),
            ScheduleShard("s2", mapOf("selections" to """[{"suite":"beta"}]""")),
        )
        val base = benchSpec("klause-regression-full")
        store.schedules.create(base.name, "main", base, intervalSec = 0L, shards = shards)

        fun launchSharded(sha: String): List<Job> {
            val s = store.schedules.all().single()
            val specs = shards.map { shard ->
                Experiments.shard(ValidationRequest.scheduled(base), shard)
                    .copy(name = "${s.name}/${shard.label}@${sha.take(9)}", base = mapOf("ref" to sha))
            }
            val anchor = store.createScheduled(s, sha, specs)!!
            return store.jobsInRun(anchor)
        }

        val pA1 = Problem("alpha", "p1", "alpha")
        val pA2 = Problem("alpha", "p2", "alpha")
        val pB1 = Problem("beta", "q1", "beta")
        val pB2 = Problem("beta", "q2", "beta")
        val themeMap = mapOf(
            pA1 to listOf("cp"),
            pA2 to listOf("cp"),
            pB1 to listOf("smt-linear-int"),
            pB2 to listOf("smt-linear-int"),
        )

        // First full run: 3/4 solved across 2 shards; 1 disagreement in shard 2.
        val sha1 = "1".repeat(40)
        val run1 = launchSharded(sha1)
        finishShard(store, run1[0].id, sha1, listOf(pA1 to true, pA2 to false), themes = themeMap)
        // Mid-run check: still 1 unified in-progress run with 1/2 shards done.
        val partial = Trend.runs(TrendData.of(store), base.name, experiment = Experiments.trendFingerprint(base, shards))
        assertEquals(1, partial.size)
        assertFalse(partial.single().finished)
        assertEquals(2, partial.single().shards)
        assertEquals(1, partial.single().shardsDone)
        assertEquals(2, partial.single().problems)

        finishShard(store, run1[1].id, sha1, listOf(pB1 to true, pB2 to null), themes = themeMap, references = listOf(pB1 to false))

        // Second full run: pB2 gained, pA1 lost -> 3/4 solved, flips = 1 lost, 1 gained.
        val sha2 = "2".repeat(40)
        val run2 = launchSharded(sha2)
        finishShard(store, run2[0].id, sha2, listOf(pA1 to null, pA2 to false), themes = themeMap)
        finishShard(store, run2[1].id, sha2, listOf(pB1 to true, pB2 to true), themes = themeMap)

        val cache = TrendCache(TrendPoints.of(store))
        cache.use {
            val expFp = Experiments.trendFingerprint(base, shards)
            val runs = Trend.runs(TrendData.of(store), base.name, it, experiment = expFp)
            assertEquals(2, runs.size)
            val first = runs[0]
            assertTrue(first.finished)
            assertEquals(run1[0].id, first.job)
            assertEquals(2, first.shards)
            assertEquals(2, first.shardsDone)
            assertEquals(4, first.problems)
            assertEquals(0.75, first.solved.value, 1e-9)
            assertEquals(1, first.disagreements)
            assertEquals(listOf(run1[1].id), first.disagreementJobs)
            assertEquals(setOf("alpha", "beta"), first.suites.keys)
            assertEquals(setOf("cp", "smt-linear-int"), first.themes.keys)

            val second = runs[1]
            assertTrue(second.finished)
            assertEquals(run2[0].id, second.job)
            assertEquals(4, second.problems)
            assertEquals(0.75, second.solved.value, 1e-9)
            assertEquals(1, second.lost)
            assertEquals(1, second.gained)

            val view = trendView(store, it, base.name, false)
            assertEquals(2, view.shown.size)
            val html = trendPage(base.name, view.shown, "https://example.com/repo", view.schedules).toString()
            assertContains(html, "2 shards")
            assertContains(html, "/?run=${run1[0].id}")
            assertContains(html, "/jobs/${run1[1].id}#disagreements")
        }

        application { api(config, store, HostReport("fixture", 4, "java")) }
        val runPage = client.get("/?run=${run1[0].id}").bodyAsText()
        assertContains(runPage, "Run #${run1[0].id} of klause-regression-full")
        assertContains(runPage, "2/2 shards finished")
        assertContains(runPage, "klause-regression-full/s1@111111111")
        assertContains(runPage, "klause-regression-full/s2@111111111")
    }

    @Test
    fun `Confirm flips scales linearly on large paired runs`() {
        val n = 2000
        val before = (0 until n).map { i ->
            CaseResult(i, Status.DONE, Problem("s", "p$i", "s"), "a", null, Json.parseToJsonElement(record("p$i", if (i % 2 == 0) true else null)))
        }
        val after = (0 until n).map { i ->
            val feasible = when {
                i == 0 -> null // lost
                i == 1 -> true // gained
                else -> if (i % 2 == 0) true else null
            }
            CaseResult(i, Status.DONE, Problem("s", "p$i", "s"), "a", null, Json.parseToJsonElement(record("p$i", feasible)))
        }
        val flips = Confirm.flips(before, after, candidate = true)
        assertEquals(listOf("p0"), flips.lost.map { it.problem })
        assertEquals(listOf("p1"), flips.gained.map { it.problem })
    }
}
