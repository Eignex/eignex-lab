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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class NomadBatchJobTest {
    private val capacity = NomadCpuCapacity(usableMHz = 10_000, logicalCpus = 4)
    private val budget = ResourceBudget(cpuMillis = 500, memoryMiB = 128)
    private val spec = NomadBatchJob("lab-probe", NomadPlatform.LINUX, "lab-probe-linux", capacity, budget,
        listOf("sh", "-c", "echo 'a b; $'"), image = "alpine@sha256:${"a".repeat(64)}")

    @Test
    fun `CPU conversion respects logical CPUs and rounds down instead of exceeding the quota`() {
        assertEquals(1250, budget.nomadCpuMHz(capacity))
        // A 500 MHz host reserve on the real 44,400 MHz / 20 CPU prototype must reduce the conversion denominator.
        assertEquals(1097, budget.nomadCpuMHz(NomadCpuCapacity(43_900, 20)))
        assertEquals(166, budget.copy(cpuMillis = 500).nomadCpuMHz(NomadCpuCapacity(1000, 3)))
        assertEquals(Int.MAX_VALUE, ResourceBudget(1000, 1).nomadCpuMHz(NomadCpuCapacity(Int.MAX_VALUE, 1)))
        assertFailsWith<IllegalArgumentException> { budget.copy(cpuMillis = 4001).nomadCpuMHz(capacity) }
        assertFailsWith<IllegalArgumentException> { budget.copy(cpuMillis = 1).nomadCpuMHz(NomadCpuCapacity(1, 4)) }
        assertFailsWith<IllegalArgumentException> { ResourceBudget(0, 1) }
        assertFailsWith<IllegalArgumentException> { ResourceBudget(1, 0) }
        assertFailsWith<IllegalArgumentException> { ResourceBudget(1, 1, 0) }
        assertFailsWith<IllegalArgumentException> { NomadCpuCapacity(1, 0) }
    }

    @Test
    fun `Linux tasks cap the whole session without taking the whole node`() {
        val job = NomadBackend.authenticatedJob(spec.render(), "session", "release")
        val group = job.getValue("TaskGroups").jsonArray.single().jsonObject
        val task = group.getValue("Tasks").jsonArray.single().jsonObject
        val config = task.getValue("Config").jsonObject
        val resources = task.getValue("Resources").jsonObject
        assertEquals("batch", job.getValue("Type").jsonPrimitive.content)
        assertEquals("docker", task.getValue("Driver").jsonPrimitive.content)
        assertEquals("true", config.getValue("cpu_hard_limit").jsonPrimitive.content)
        assertEquals("128", config.getValue("memory_hard_limit").jsonPrimitive.content)
        assertEquals("1250", resources.getValue("CPU").jsonPrimitive.content)
        assertEquals(resources.getValue("MemoryMB"), config.getValue("memory_hard_limit"))
        assertFalse("MemoryMaxMB" in resources) // No memory oversubscription is required for the hard limit.
        assertFalse("Cores" in resources)
        assertEquals("echo 'a b; $'", config.getValue("args").jsonArray.last().jsonPrimitive.content)
        assertEquals("0", group.getValue("RestartPolicy").jsonObject.getValue("Attempts").jsonPrimitive.content)
        val disconnect = group.getValue("Disconnect").jsonObject
        assertEquals("60000000000", disconnect.getValue("LostAfter").jsonPrimitive.content)
        assertEquals("false", disconnect.getValue("Replace").jsonPrimitive.content)
        assertFalse(job.toString().contains("distinct_hosts"))
        assertFalse(job.toString().contains("affinity"))
        val constraints = job.getValue("Constraints").jsonArray.map { it.jsonObject }
        assertTrue(constraints.any { it.getValue("LTarget").jsonPrimitive.content == "${'$'}{attr.cpu.usablecompute}" &&
            it.getValue("RTarget").jsonPrimitive.content == "10000" })
        assertTrue(constraints.any { it.getValue("LTarget").jsonPrimitive.content == "${'$'}{attr.cpu.numcores}" &&
            it.getValue("RTarget").jsonPrimitive.content == "4" })
    }

    @Test
    fun `cloud interruption status is a read only host volume rather than a control credential`() {
        val group = spec.copy(statusHostVolume = "lab-status").render().getValue("TaskGroups").jsonArray.single().jsonObject
        assertEquals("lab-status", group.getValue("Volumes").jsonObject.getValue("status").jsonObject.getValue("Source").jsonPrimitive.content)
        val task = group.getValue("Tasks").jsonArray.single().jsonObject
        assertEquals("true", task.getValue("VolumeMounts").jsonArray.single().jsonObject.getValue("ReadOnly").jsonPrimitive.content)
        assertEquals("/lab-status/draining", task.getValue("Env").jsonObject.getValue("LAB_WORKER_DRAIN_FILE").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> { spec.copy(statusHostVolume = "private-identity") }
    }

    @Test
    fun `native Mac uses raw execution and declares advisory enforcement`() {
        val job = NomadBackend.authenticatedJob(spec.copy(platform = NomadPlatform.MAC, nodeClass = "lab-probe-mac", image = null).render(),
            "session", "release")
        val group = job.getValue("TaskGroups").jsonArray.single().jsonObject
        val task = group.getValue("Tasks").jsonArray.single().jsonObject
        assertEquals("0", group.getValue("Disconnect").jsonObject.getValue("LostAfter").jsonPrimitive.content)
        assertEquals("raw_exec", task.getValue("Driver").jsonPrimitive.content)
        assertFalse("cpu_hard_limit" in task.getValue("Config").jsonObject)
        assertFalse("image" in task.getValue("Config").jsonObject)
        assertEquals("advisory-native", job.getValue("Meta").jsonObject.getValue("lab_cpu_enforcement").jsonPrimitive.content)
        assertTrue(job.getValue("Constraints").toString().contains("darwin"))
    }

    @Test
    fun `invalid or misleading session definitions fail before submission`() {
        assertFailsWith<IllegalArgumentException> { spec.copy(image = "alpine:latest") }
        assertFailsWith<IllegalArgumentException> { spec.copy(platform = NomadPlatform.MAC) }
        assertFailsWith<IllegalArgumentException> { spec.copy(command = emptyList()) }
        assertFailsWith<IllegalArgumentException> { spec.copy(id = "../other-job") }
        assertFailsWith<IllegalArgumentException> { spec.copy(schemaVersion = 2) }
        assertFailsWith<IllegalArgumentException> { spec.copy(environment = mapOf("LAB_SESSION_PARALLEL" to "999")) }
    }

    @Test
    fun `lab priorities map monotonically into Nomad Priority with default 50`() {
        assertEquals(1, nomadPriority(-100))
        assertEquals(1, nomadPriority(-49))
        assertEquals(48, nomadPriority(-2))
        assertEquals(50, nomadPriority(0))
        assertEquals(60, nomadPriority(10))
        assertEquals(70, nomadPriority(20))
        assertEquals(90, nomadPriority(40))
        assertEquals(98, nomadPriority(100))
        assertEquals(99, nomadPriority(101))
        assertEquals(100, nomadPriority(200))
        val tiers = listOf(-100, -10, -2, 0, 1, 10, 20, 40, 50, 100, 101, 200)
        assertEquals(tiers.map(::nomadPriority).sorted(), tiers.map(::nomadPriority))
        assertTrue(tiers.zipWithNext().all { (a, b) -> nomadPriority(a) < nomadPriority(b) })
        assertEquals("50", spec.render().getValue("Priority").jsonPrimitive.content)
        assertEquals("70", spec.render(20).getValue("Priority").jsonPrimitive.content)
        assertEquals("98", spec.render(100).getValue("Priority").jsonPrimitive.content)
    }
}
