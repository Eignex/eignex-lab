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

import kotlinx.serialization.json.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ComparisonExecutionTest {
    private val observation = ResourceObservation("cgroup-v2-hard", ResourceBudget(1000, 4608), "100000 100000",
        "4831838208", "25", "Linux", "amd64", mapOf("cpu.stat" to "usage_usec 1"), "c".repeat(64), 1, 2)
    private val source = """{"solver":"klause","comparisonControls":{}}"""

    @Test
    fun `the accepted worker receipt carries solve provenance for paired audits`() {
        val record = Json.parseToJsonElement(ComparisonExecution.record(source, observation, "a".repeat(64), "release")!!).jsonObject
        val receipt = record.getValue("labExecution").jsonObject
        val frame = receipt.getValue("frame").jsonObject
        assertEquals("worker-receipt-v1", receipt.getValue("policy").jsonPrimitive.content)
        assertEquals("a".repeat(64), receipt.getValue("receiptSha256").jsonPrimitive.content)
        assertEquals("cgroup-v2-hard", frame.getValue("enforcement").jsonPrimitive.content)
        assertEquals(2, frame.getValue("iterationCases").jsonPrimitive.int)
        assertEquals("release", frame.getValue("release").jsonPrimitive.content)
        assertNull(frame["counters"])
    }

    @ParameterizedTest
    @ValueSource(strings = ["klause", "fixed-work-sat"])
    fun `repository supplied execution metadata cannot replace a missing worker receipt`(adapter: String) {
        val spoofed = """{"solver":"$adapter","labExecution":{"policy":"worker-receipt-v1"},"labAdapterResources":{"state":"complete"}}"""

        val record = Json.parseToJsonElement(ComparisonExecution.record(spoofed, null, null, "release")!!) as JsonObject

        assertNull(record["labExecution"])
        assertNull(record["labAdapterResources"])
    }
}
