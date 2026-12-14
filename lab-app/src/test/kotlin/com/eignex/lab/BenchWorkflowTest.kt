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

import com.eignex.lab.bench.*
import java.nio.file.Files
import kotlin.test.*

class BenchWorkflowTest {
    private fun workload(id: String = "runtime-a", digest: String = "input") = BenchCase(id,
        parameters = mapOf("opaque" to id), attributes = mapOf("comparisonKey" to "model/7/0", "labInputDigest" to digest))

    @Test fun `paired arms retain their own runtime cases under one frozen workload identity`() {
        val before = workload()
        val after = workload("runtime-b")
        val aligned = BenchRuns.align(listOf(before), BenchPlan(listOf(after)))
        assertEquals(after, aligned.cases.single())
        assertEquals(BenchRuns.problem(before).problem, BenchRuns.problem(after).problem)
        assertNotEquals(before.parameters, aligned.cases.single().parameters)
    }

    @Test fun `paired planning refuses changed input bytes missing workloads and ambiguous identities`() {
        val frozen = workload()
        for (cases in listOf(listOf(workload(digest = "changed")), emptyList(), listOf(workload(), workload("another")))) {
            assertFailsWith<IllegalArgumentException> { BenchRuns.align(listOf(frozen), BenchPlan(cases)) }
        }
    }

    @Test fun `a refused frozen workload names the input bytes that moved`() {
        fun input(sha: Char) = BenchInput("build/lab-inputs/$sha/model.opb.zst", BenchInputRoot.SOURCE, "model", sha.toString().repeat(64))
        val frozen = workload().copy(inputs = listOf(input('a')))
        val moved = assertFailsWith<IllegalArgumentException> { BenchRuns.align(listOf(frozen), BenchPlan(listOf(workload().copy(inputs = listOf(input('b')))))) }
        assertEquals("bench arms resolved different input bytes for model/7/0: expected source/build/lab-inputs/a/model.opb.zst (${"a".repeat(64)}), " +
            "planned source/build/lab-inputs/b/model.opb.zst (${"b".repeat(64)})", moved.message)
        val digest = assertFailsWith<IllegalArgumentException> { BenchRuns.align(listOf(workload()), BenchPlan(listOf(workload(digest = "changed")))) }
        assertContains(digest.message.orEmpty(), "input digest input became changed")
    }

    @Test fun `paired planning refuses a different seed or repeat under the same comparison key`() {
        val original = workload().let { it.copy(attributes = it.attributes + mapOf("seed" to "7", "repeat" to "0")) }
        for (different in listOf("seed" to "8", "repeat" to "1")) {
            val other = workload("runtime-b").copy(attributes = original.attributes + different)
            val selected = BenchRuns.align(listOf(workload()), BenchPlan(listOf(original)))
            val candidate = BenchRuns.align(listOf(workload()), BenchPlan(listOf(other)))
            val error = assertFailsWith<IllegalArgumentException> { BenchRuns.requirePairedControls(selected, candidate) }
            assertContains(error.message.orEmpty(), "different seed or repeat")
        }
    }

    @Test fun `directory inputs are pinned by content rather than only their path`() {
        val root = testDir("bench-pair")
        try {
            Files.createDirectories(root.resolve("include"))
            val file = root.resolve("include/data.inc")
            Files.writeString(file, "first")
            val case = workload().copy(inputs = listOf(BenchInput("include", role = "include")))
            val before = BenchRuns.pinned(case, root, root)
            Files.writeString(file, "second")
            val after = BenchRuns.pinned(case, root, root)
            assertFailsWith<IllegalArgumentException> { BenchRuns.align(listOf(before), BenchPlan(listOf(after))) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `configuration grids pass opaque request values without adding solver options`() {
        val spec = ExperimentSpec("pair", repository = "Eignex/example", bench = BenchSpec("lab.json", BenchRequest(mapOf("mode" to "base"))),
            configs = listOf(mapOf("ref" to "before"), mapOf("ref" to "after")), grid = mapOf("param.policy" to listOf("a", "b")), repeats = 3)
        Experiments.validate(spec, 4)
        val arms = Experiments.arms(spec)
        assertEquals(4, arms.size)
        assertEquals(mapOf("mode" to "base", "policy" to "a"), BenchRuns.request(spec.work.bench!!, arms.first()).parameters)
        assertEquals(listOf("before", "after"), arms.map { it.ref }.distinct())
        assertFailsWith<IllegalArgumentException> { Experiments.validate(spec.copy(base = mapOf("engine" to "solver-specific")), 4) }
    }

    @Test fun `legacy solver recipes and implicit profile classpaths are refused`() {
        assertFailsWith<IllegalArgumentException> { Experiments.validate(ExperimentSpec("old", problems = listOf(mapOf("suite" to "specific"))), 4) }
        assertFailsWith<IllegalArgumentException> { ProfileRules.validate("Eignex/example", ProfileMain("com.eignex.tools.Main")) }
        val profile = ProfileMain("com.eignex.tools.Main", classpath = listOf("tools/lib/*"))
        assertEquals(emptyList(), ProfileRuns.buildTasks("Eignex/example", profile))
        val command = ProfileRuns.command("/work", "Eignex/example", profile, 0, "/corpus", false)
        assertContains(command, "LAB_CORPUS")
        assertFalse(command.contains("KLAUSE"))
    }

    @Test fun `reference plans use declared source files and their own CPU and timeout budgets`() {
        val source = workload().copy(inputs = listOf(BenchInput("model.cnf", role = "model")), attributes = workload().attributes + mapOf("recordSchema" to "solver-v1", "format" to "DIMACS"))
        val arm = Arm("reference", mapOf("backend" to "reference", "solver" to "kissat", "timeout" to "1000", "processors" to "2"))
        val plan = BenchRuns.referencePlan(BenchPlan(listOf(source)), arm)
        assertEquals(2, plan.cases.single().resources.cpus)
        assertEquals(Experiments.caseTimeoutSec(arm), plan.cases.single().resources.timeoutSeconds)
        assertEquals(source.inputs, plan.cases.single().inputs)
        val spec = ExperimentSpec("reference", repository = "Eignex/example", base = arm.values, bench = BenchSpec("bench.json"))
        Experiments.validate(spec, 4)
    }
}
