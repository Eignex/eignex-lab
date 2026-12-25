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

import com.eignex.lab.checker.LabCheck
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DbCompactionTest {
    private val host = HostReport("Test/Arm64", 4, "java")

    /** A solver record as [BenchRuns.record] writes it, the domain record repeated as its envelope's details, then the
     *  keys the lab adds before storing it. */
    private fun solverRecord(producer: String? = null): JsonObject {
        val domain = Json.parseToJsonElement("""{"kind":"optimize","objective":7,"finalWitness":"${"w".repeat(256)}",
            "stats":{"solveTime":"9.5"${producer?.let { ",\"${StoredRecords.PRODUCER_RECORD}\":$it" } ?: ""}},
            "${StoredRecords.PROVENANCE}":${provenance(1)}}""").jsonObject
        val envelope = Json.parseToJsonElement("""{"caseId":"c","status":"OK","metrics":{"m":1},"artifacts":{},"message":null,"protocolVersion":1}""").jsonObject
        return JsonObject(domain + (StoredRecords.BENCH to JsonObject(envelope + ("details" to domain))) +
            ("labExecution" to JsonPrimitive("e")))
    }

    @Test fun `a bench envelope keeps its details once and reads back as written`() {
        val written = solverRecord()
        val compacted = assertNotNull(StoredRecords.compact(written.toString()))
        val stored = Json.parseToJsonElement(compacted.text).jsonObject
        val bench = stored.getValue(StoredRecords.BENCH).jsonObject
        assertNull(bench["details"], "the details are not stored twice")
        assertEquals(listOf("labExecution"), bench.getValue(StoredRecords.DETAILS_OMITTED).jsonArray.map { it.jsonPrimitive.content })
        assertTrue(compacted.text.length * 2 < written.toString().length)
        val provenances = mapOf(compacted.provenance!!.first to written.getValue(StoredRecords.PROVENANCE))
        assertEquals(written, StoredRecords.inflate(stored, provenances::get))
        assertNull(StoredRecords.compact(compacted.text), "a compacted record stays as it is")
    }

    @Test fun `a stored record keeps its case's peak memory`() {
        val execution = Json.parseToJsonElement("""{"policy":"worker-receipt-v1","receiptSha256":"${"a".repeat(64)}",
            "frame":{"os":"Linux"},"resources":{"maxRssKiB":2621440}}""")
        val written = JsonObject(solverRecord() + ("labExecution" to execution))
        val compacted = assertNotNull(StoredRecords.compact(written.toString()))
        val stored = Json.parseToJsonElement(compacted.text).jsonObject
        assertEquals(execution, stored["labExecution"])
        val provenances = mapOf(compacted.provenance!!.first to written.getValue(StoredRecords.PROVENANCE))
        assertEquals(written, StoredRecords.inflate(stored, provenances::get))
    }

    @Test fun `details that differ from the record are kept, and a cut producer record is cut in both`() {
        val written = solverRecord()
        val bench = written.getValue(StoredRecords.BENCH).jsonObject
        val drifted = JsonObject(written + (StoredRecords.BENCH to JsonObject(bench + ("details" to
            JsonObject(bench.getValue("details").jsonObject + ("objective" to JsonPrimitive(8)))))))
        val kept = Json.parseToJsonElement(assertNotNull(StoredRecords.compact(drifted.toString())).text).jsonObject
        assertNotNull(kept.getValue(StoredRecords.BENCH).jsonObject["details"], "different details are not dropped")

        val withProducer = solverRecord(producer = producer(timeToBest = 42))
        val compacted = assertNotNull(StoredRecords.compact(withProducer.toString()))
        val stored = Json.parseToJsonElement(compacted.text).jsonObject
        assertNull(stored.getValue(StoredRecords.BENCH).jsonObject["details"])
        val provenances = mapOf(compacted.provenance!!.first to withProducer.getValue(StoredRecords.PROVENANCE))
        val read = StoredRecords.inflate(stored, provenances::get)!!.jsonObject
        assertEquals(read.getValue("stats"), read.getValue(StoredRecords.BENCH).jsonObject.getValue("details").jsonObject.getValue("stats"))
    }

    /** A build provenance like the bench's: tens of kilobytes, one per arm here, with numbers and text kept as written. */
    private fun provenance(arm: Int, kib: Int = 4): String {
        val files = (0 until kib * 8).joinToString(",") { "\"lib/dep-$it.jar\":\"${"%064x".format(arm * 100_000 + it)}\"" }
        return """{"distribution":{$files},"runtime":"OpenJDK 21.0.4+7 ü","runtimeOptions":{"KLAUSE_CLI_OPTS":"-Xmx3g"},
            "osName":"Mac OS X","osArch":"aarch64","cores":1.0,"seed":1e3,"arm":$arm,"empty":{},"none":null}"""
    }

    /** The producer record an SMT or MPS check keeps, pretty-printed as the bench writes it, as a JSON string. */
    private fun producer(timeToBest: Long?, kib: Int = 2): String {
        val text = "{\n    \"problem\": \"p\",\n" + (timeToBest?.let { "    \"timeToBestMs\": $it,\n" } ?: "") +
            "    \"finalWitness\": \"${"x".repeat(kib * 1024)}\",\n    \"stats\": {\"exit\": \"0\"}\n}"
        return JsonPrimitive(text).toString()
    }

    /** A case record as the bench writes it, pretty-printed; [withdrawn] moves its claim aside as a failed check does. */
    private fun record(index: Int, arm: Int, withdrawn: Boolean = false, producer: String? = null, kib: Int = 4): String {
        val stats = buildList {
            add("\"solveTime\": \"9.5\"")
            if (withdrawn) {
                add("\"sourceValidation\": \"unknown\"")
                add("\"reportedFeasible\": \"true\"")
                add("\"reportedObjective\": \"81.0\"")
                add("\"reportedProven\": \"false\"")
            }
            producer?.let { add("\"sourceValidationProducerRecordJson\": $it") }
            add("\"sourceValidationRecordSha256\": \"${"r".repeat(64)}\"")
        }.joinToString(",\n    ")
        return """{
  "problem": "p$index",
  "solver": "klause",
  "kind": "optimize",
  "feasible": ${if (withdrawn) "null" else "true"},
  "objective": ${if (withdrawn) "null" else "81.0"},
  "proven": false,
  "timeToBestMs": ${if (withdrawn) "null" else "40"},
  "budgetMs": 10000,
  "buildProvenance": ${provenance(arm, kib)},
  "finalWitness": "(model (define-fun x () Int $index))",
  "sourceHashes": {"model": "${"s".repeat(64)}"},
  "attribution": {"arm": "a$arm"},
  "stats": {
    $stats
  }
}"""
    }

    private val check = LabCheck(policy = "lab-test-v1", state = LabCheck.VALID, reason = "accepted", checker = "test").json()

    /** An experiment of [problems] problems on [arms] arms, without records. */
    private fun experiment(store: Store, problems: Int, arms: Int): Long {
        val id = store.create("compact", "main", emptyList(), experiment = ExperimentSpec("compact", listOf(mapOf("suite" to "s"))))
        store.plan(id, (0 until arms).map { PlannedArm(Arm("a$it", emptyMap()), "abc") }, (0 until problems).map { Problem("s", "p$it") },
            Experiments.cases(problems, arms, emptyList()), List(problems * arms) { "true" to 1L })
        return id
    }

    /** Each case's record as the bench wrote it: case i is arm i % arms; every third has a withdrawn claim. */
    private fun records(store: Store, id: Long, kib: Int = 4): Map<Int, String> {
        val arms = store.plans.arms(id).size
        return store.plans.casePlan(id).associate { case ->
            val arm = store.plans.arms(id).indexOfFirst { it.arm.label == case.arm }
            val withdrawn = case.index % 3 == 0
            case.index to record(case.index, arm, withdrawn, if (case.index % 2 == 0) producer(if (withdrawn) 7000L + case.index else 5L, kib) else null, kib)
                .also { check(arms > 0) }
        }
    }

    /** Write [records] straight into the database, as a lab before the compaction stored them. */
    private fun storeRaw(file: Path, id: Long, records: Map<Int, String>) =
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("UPDATE cases SET record = ? WHERE job_id = ? AND idx = ?").use { s ->
                for ((index, record) in records) {
                    s.setString(1, record)
                    s.setLong(2, id)
                    s.setInt(3, index)
                    s.executeUpdate()
                }
            }
        }

    private fun storedText(file: Path, id: Long, index: Int): String = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
        c.prepareStatement("SELECT record FROM cases WHERE job_id = ? AND idx = ?").use { s ->
            s.setLong(1, id)
            s.setInt(2, index)
            s.executeQuery().use { r -> r.next(); r.getString(1) }
        }
    }

    /** [record] as the lab reads it once stored: its producer record cut to its time to best, all else as written. */
    private fun expected(record: String): JsonElement {
        val parsed = Json.parseToJsonElement(record).jsonObject
        val stats = parsed.getValue("stats").jsonObject
        val text = (stats["sourceValidationProducerRecordJson"] as? JsonPrimitive)?.content ?: return parsed
        val time = Json.parseToJsonElement(text).jsonObject["timeToBestMs"]
        val trimmed = JsonObject(if (time != null) mapOf("timeToBestMs" to time) else emptyMap()).toString()
        return JsonObject(parsed + ("stats" to JsonObject(stats + ("sourceValidationProducerRecordJson" to JsonPrimitive(trimmed)))))
    }

    private fun json(element: JsonElement?) = Json.encodeToString(JsonElement.serializer(), element!!)

    @Test
    fun `a record reads back whole, its provenance kept once, in the pages and every export`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val id = experiment(store, problems = 6, arms = 2)
        val records = records(store, id)
        for ((index, record) in records) store.caseRecord(id, index, record)
        store.plans.caseCheck(id, 1, check)

        val stored = storedText(config.database, id, 1)
        assertContains(stored, "\"buildProvenanceRef\":\"")
        assertFalse("\"buildProvenance\"" in stored)
        assertEquals(2, store.maintenance.database().provenances)
        for (case in store.plans.cases(id)) {
            // Byte for byte as the bench wrote it, once serialized as every reader serializes it.
            val want = withLabCheck(expected(records.getValue(case.index)), if (case.index == 1) check else null)
            assertEquals(json(want), json(case.record), "case ${case.index}")
        }
        assertEquals(json(Json.parseToJsonElement(records.getValue(1))), json(Json.parseToJsonElement(store.plans.caseRecordText(id, 1)!!)))
        assertEquals(store.plans.cases(id), store.plans.cases(id, 0, 100))
        testApplication {
            application { api(config, store, host) }
            val array = Json.parseToJsonElement(client.get("/experiments/$id/cases").bodyAsText()).jsonArray
            val lines = client.get("/experiments/$id/cases.jsonl").bodyAsText().lines().filter { it.isNotEmpty() }.map(Json::parseToJsonElement)
            assertEquals(lines, array.toList())
            for (line in lines) {
                val index = line.jsonObject.getValue("index").jsonPrimitive.content.toInt()
                val want = withLabCheck(expected(records.getValue(index)), if (index == 1) check else null)
                assertEquals(json(want), json(line.jsonObject.getValue("record")))
            }
        }
    }

    @Test
    fun `page records keep outcomes witnesses and bench metrics without expanding duplicate details`() {
        val config = Config(dataDir = testDir("lab"), auth = Auth.Disabled)
        val store = Store(config.database)
        val id = experiment(store, problems = 1, arms = 1)
        val domain = Json.parseToJsonElement(record(0, 0)).jsonObject
        val envelope = Json.parseToJsonElement("""{"caseId":"p0","status":"success","metrics":[
            {"name":"elapsed","value":9.5,"unit":"s","direction":"lower"}],
            "artifacts":[{"path":"result.txt"}],"protocolVersion":1}""").jsonObject
        val written = JsonObject(domain + ("labBench" to JsonObject(envelope + ("details" to domain))))
        // Cover both historical uncompressed records and records written through the current compactor.
        for (raw in listOf(true, false)) {
            if (raw) storeRaw(config.database, id, mapOf(0 to written.toString()))
            else store.caseRecord(id, 0, written.toString())
            val whole = store.plans.cases(id).single().record!!
            val page = store.plans.pageCases(id).single().record!!.jsonObject
            assertEquals(Outcome.of(whole), Outcome.of(page))
            assertEquals(domain["finalWitness"], page["finalWitness"])
            assertEquals(envelope, JsonObject(page.getValue("labBench").jsonObject - StoredRecords.DETAILS_OMITTED))
            assertEquals(assertNotNull(BenchRuns.result(whole.toString())).copy(details = null),
                assertNotNull(BenchRuns.result(page.toString())))
            assertNull(page["buildProvenance"])
            assertNull(page["buildProvenanceRef"])
            assertTrue(page.toString().length * 4 < whole.toString().length)
            assertEquals(json(written), json(whole), "full exports retain the original details and provenance")
        }
    }

    @Test
    fun `the producer record is cut to its time to best, which a withdrawn claim still gets back`() {
        val store = Store(testDir("lab").resolve("lab.db"))
        val id = experiment(store, problems = 1, arms = 1)
        store.caseRecord(id, 0, record(0, 0, withdrawn = true, producer = producer(7000)))

        val stats = store.plans.cases(id).single().record!!.jsonObject.getValue("stats").jsonObject
        assertEquals("{\"timeToBestMs\":7000}", stats.getValue("sourceValidationProducerRecordJson").jsonPrimitive.content)
        assertEquals("r".repeat(64), stats.getValue("sourceValidationRecordSha256").jsonPrimitive.content)
        assertEquals(7000L, Outcome.of(store.plans.cases(id).single().record)!!.timeToBestMs)
        assertEquals(7000L, Outcome.of(store.plans.scoringCases(id).single().record)!!.timeToBestMs)
        assertTrue(Outcome.withdrawn(store.plans.cases(id).single().record!!.jsonObject))
    }

    @Test
    fun `the migration compacts old records, resumes mid-way, and changes nothing done again`() {
        val file = testDir("lab").resolve("lab.db")
        var store = Store(file)
        val id = experiment(store, problems = 10, arms = 3)
        val records = records(store, id)
        storeRaw(file, id, records)
        store.plans.caseCheck(id, 4, check)
        val scoring = store.plans.scoringCases(id).map { it.copy(record = it.record) }
        val outcomes = store.plans.cases(id).map { Outcome.of(it.record) }

        store.maintenance.startCompaction()
        val partway = store.maintenance.compactBatch(7)
        assertEquals(7, partway.scanned)
        assertNull(partway.migratedAt)
        assertTrue("\"buildProvenance\"" in storedText(file, id, 20))

        store = Store(file) // a restart
        val done = DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0).migrate()
        assertEquals(30, done.scanned)
        assertEquals(30, done.changed)
        assertNotNull(done.migratedAt)
        assertTrue(done.bytesAfter < done.bytesBefore / 2)
        assertEquals(3, store.maintenance.database().provenances)
        for (case in store.plans.cases(id)) {
            val want = withLabCheck(expected(records.getValue(case.index)), if (case.index == 4) check else null)
            assertEquals(json(want), json(case.record), "case ${case.index}")
        }
        // Scoring reads exactly what it read before.
        assertEquals(scoring, Store(file).plans.scoringCases(id))
        assertEquals(outcomes, store.plans.cases(id).map { Outcome.of(it.record) })

        // Done again from the start, it finds nothing to change.
        val stored = (0 until 30).map { storedText(file, id, it) }
        DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().execute("DELETE FROM compaction") }
        val again = DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0).migrate()
        assertEquals(30, again.scanned)
        assertEquals(0, again.changed)
        assertEquals(stored, (0 until 30).map { storedText(file, id, it) })
        assertEquals(again, DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0).migrate())
    }

    @Test
    fun `a newer compaction version goes over records an earlier pass finished`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val id = experiment(store, problems = 3, arms = 1)
        val written = solverRecord()
        storeRaw(file, id, (0 until 3).associateWith { written.toString() })
        // As the first compaction left its state: done, before envelopes were kept once.
        DriverManager.getConnection("jdbc:sqlite:$file").use {
            it.createStatement().execute("""INSERT OR REPLACE INTO compaction (id, state) VALUES (0, '{"migratedAt":1,"vacuum":"kept"}')""")
        }

        val done = DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0).migrate()

        assertEquals(StoredRecords.VERSION, done.version)
        assertEquals(3, done.changed)
        assertEquals("kept", done.vacuum)
        assertTrue((0 until 3).all { "\"details\"" !in storedText(file, id, it) })
        assertTrue(store.plans.cases(id).all { json(it.record) == json(written) }, "whole records read back as written")
        assertEquals(done, DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0).migrate())
    }

    @Test
    fun `provenances keep their shared harness and runtime once and read back whole`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val id = experiment(store, problems = 2, arms = 1)
        val harness = """{"klause":"${"h".repeat(4096)}","tool":"v1"}"""
        fun provenanceWith(options: String) = """{"harness":$harness,"runtime":{"vm":"${"r".repeat(2048)}"},"runtimeOptions":{"o":"$options"}}"""
        fun withProvenance(options: String) = """{"kind":"satisfy","feasible":true,"buildProvenance":${provenanceWith(options)}}"""
        // One case written before parts were kept once, stored whole as an earlier release did.
        val old = withProvenance("old")
        val oldCompacted = assertNotNull(StoredRecords.compact(old))
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("INSERT INTO provenances (sha, provenance) VALUES (?, ?)").use {
                it.setString(1, oldCompacted.provenance!!.first); it.setString(2, oldCompacted.provenance!!.second); it.executeUpdate()
            }
            c.prepareStatement("UPDATE cases SET record = ? WHERE job_id = ? AND idx = 0").use { it.setString(1, oldCompacted.text); it.setLong(2, id); it.executeUpdate() }
        }
        val fresh = withProvenance("new")
        store.caseRecord(id, 1, fresh)

        var cursor: Long? = 0L
        while (cursor != null) cursor = store.plans.splitProvenances(cursor)

        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().executeQuery("SELECT count(*), sum(length(part)) FROM provenance_parts").use { r ->
                r.next(); assertEquals(2, r.getInt(1), "one harness and one runtime, shared by both provenances")
            }
            c.createStatement().executeQuery("SELECT provenance FROM provenances").use { r ->
                while (r.next()) assertFalse("\"harness\":" in r.getString(1), "no provenance keeps the harness inline")
            }
        }
        val read = Store(file).plans.cases(id).associate { it.index to json(it.record) }
        assertEquals(json(Json.parseToJsonElement(old)), read[0])
        assertEquals(json(Json.parseToJsonElement(fresh)), read[1])
    }

    @Test
    fun `a record written during the migration is left as its writer stored it`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val id = experiment(store, problems = 2, arms = 1)
        val records = records(store, id)
        storeRaw(file, id, records)
        store.maintenance.startCompaction()
        val newer = record(0, 0, kib = 1).replace("\"p0\"", "\"p0-again\"")
        store.caseRecord(id, 0, newer)
        store.maintenance.compactBatch(10)
        assertEquals(json(expected(newer)), json(store.plans.cases(id)[0].record))
    }

    @Test
    fun `new records are written compacted and imports too`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val spec = ExperimentSpec("imported", listOf(mapOf("suite" to "s")))
        val id = store.importExperiment("imported", "main", "abc", spec, listOf(PlannedArm(Arm("a0", emptyMap()), "abc")),
            listOf(Problem("s", "p0")), listOf(Case(0, 0, null) to record(0, 0, producer = producer(3))), listOf("true"))
        val stored = storedText(file, id, 0)
        assertContains(stored, "buildProvenanceRef")
        assertContains(stored, "{\\\"timeToBestMs\\\":3}")
        assertEquals(json(expected(record(0, 0, producer = producer(3)))), json(store.plans.cases(id).single().record))
    }

    @Test
    fun `a synthetic database shrinks to a fraction once compacted and vacuumed`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val id = experiment(store, problems = 100, arms = 4)
        val records = records(store, id, kib = 40)
        storeRaw(file, id, records)
        DriverManager.getConnection("jdbc:sqlite:$file").use { it.createStatement().execute("PRAGMA wal_checkpoint(TRUNCATE)") }
        val before = store.maintenance.database()
        val compaction = DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0, vacuumMinFreeBytes = 0)
        compaction.migrate()
        assertFalse(DbCompaction(store, { 0 }, { false }, log = {}, vacuumMinFreeBytes = 0).maybeVacuum())
        assertContains(store.maintenance.compaction().vacuum!!, "skipped")
        assertFalse(DbCompaction(store, { Long.MAX_VALUE }, { true }, log = {}, vacuumMinFreeBytes = 0).maybeVacuum())

        assertTrue(compaction.maybeVacuum())
        val after = store.maintenance.database()
        assertTrue(after.bytes < before.bytes / 5, "${before.bytes} → ${after.bytes}")
        assertTrue(Files.size(file) < before.bytes / 5)
        assertTrue(after.freeBytes < after.bytes / 10)
        assertFalse(Files.exists(store.maintenance.vacuumMarker))
        assertContains(store.maintenance.compaction().vacuum!!, "MB →")
        assertEquals(DbCompaction.AUTO_VACUUM_INCREMENTAL, store.maintenance.autoVacuumMode())
        for (case in store.plans.cases(id)) assertEquals(json(expected(records.getValue(case.index))), json(case.record))

        // Once auto_vacuum is INCREMENTAL, deleting rows reclaims space even while busy() is true and free disk is 0.
        store.finish(id, Status.DONE)
        assertTrue(store.deleteJob(id))
        val beforeIncremental = store.maintenance.database()
        assertTrue(beforeIncremental.freelistCount > 20, "expected many free pages to verify full stepping: ${beforeIncremental.freelistCount}")
        val singleStep = store.maintenance.incrementalVacuum(16)
        assertEquals(16L, singleStep, "incrementalVacuum must step to completion, not stop at 1 page")
        val incremental = DbCompaction(store, { 0L }, { true }, log = {}, pauseMs = 0, vacuumMinFreeBytes = 0)
        assertTrue(incremental.maybeVacuum())
        val afterIncremental = store.maintenance.database()
        assertTrue(afterIncremental.bytes < beforeIncremental.bytes, "${beforeIncremental.bytes} → ${afterIncremental.bytes}")
        assertContains(store.maintenance.compaction().vacuum!!, "incremental:")
    }

    @Test
    fun `a write waits for a vacuum in another process, and only for it`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file, busyTimeoutMs = 100)
        val id = store.create("j", "main", listOf("true" to 1L), experiment = ExperimentSpec("j"))
        fun holdLock(ms: Long) = DriverManager.getConnection("jdbc:sqlite:$file").let { c ->
            c.createStatement().execute("BEGIN IMMEDIATE")
            thread { Thread.sleep(ms); c.createStatement().execute("COMMIT"); c.close() }
        }

        Files.writeString(store.maintenance.vacuumMarker, "now")
        val holder = holdLock(600)
        assertTrue(store.setPriority(id, 3))
        holder.join()
        Files.delete(store.maintenance.vacuumMarker)

        val other = holdLock(1500)
        assertFailsWith<SQLException> { store.setPriority(id, 4) }
        other.join()
    }

    @Test
    fun `the disk page shows the database and the compaction's progress`() {
        val database = DatabaseReport(4096, 1000, 250, 3, Compaction(total = 200, scanned = 50, changed = 40, bytesBefore = 4_000_000,
            bytesAfter = 1_000_000, startedAt = 1))
        val page = diskPage(null, database = database)
        assertContains(page, "<h2>Database</h2>")
        assertContains(page, "50 of 200 case records (25%)")
        assertContains(page, "3 distinct build provenances")

        val done = diskPage(null, database = database.copy(compaction = database.compaction.copy(migratedAt = 1_000L)))
        assertContains(done, "compaction: done <span title=")
        assertFalse("&lt;span" in done, "completed compaction timestamp must not be HTML-escaped")
    }

    @Test
    fun `verbose non-scoring stats compress losslessly while keeping SQL-read stats inline`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val id = experiment(store, problems = 1, arms = 1)
        val extraStats = (0 until 200).joinToString(",") { "\"presolveInvocation_pass_$it\":\"sig-${"a".repeat(48)}-$it\"" }
        val inner = """{"problem":"p0","kind":"satisfy","feasible":true,"stats":{"solveTime":123,"labDebug":"false","labMeasurement":"compilation",$extraStats}}"""
        val raw = """{"problem":"p0","kind":"satisfy","feasible":true,"stats":{"solveTime":123,"labDebug":"false","labMeasurement":"compilation",$extraStats},"labBench":{"schema":"lab-bench-v1","details":$inner}}"""
        store.caseRecord(id, 0, raw)

        val stored = storedText(file, id, 0)
        assertTrue(stored.length < raw.length / 4, "expected >4x shrinkage: ${raw.length} -> ${stored.length}")
        assertContains(stored, StoredRecords.EXTRA_STATS)
        assertContains(stored, "\"labDebug\":\"false\"")
        assertContains(stored, "\"labMeasurement\":\"compilation\"")
        assertFalse("presolveInvocation_pass_0" in stored, "verbose stats should not stay inline")

        val scoring = store.plans.scoringCases(id).single()
        assertEquals(true, scoring.instrumented)
        assertEquals("123", scoring.record?.jsonObject?.get("stats")?.jsonObject?.get("solveTime")?.jsonPrimitive?.content)
        assertFalse(StoredRecords.EXTRA_STATS in scoring.record!!.jsonObject)

        val full = store.plans.cases(id).single().record!!
        assertEquals(Json.parseToJsonElement(raw), full)
        assertEquals(Json.parseToJsonElement(raw), Json.parseToJsonElement(assertNotNull(store.plans.caseRecordText(id, 0))))
        assertFalse(StoredRecords.EXTRA_STATS in (com.eignex.lab.worker.RecordTransfer.compact(raw)?.text.orEmpty()),
            "wire transfer compaction must not emit labStatsZstd for older coordinators")
    }

    @Test
    fun `large lab_check verdicts compress losslessly and migrate through DbCompaction`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val id = experiment(store, problems = 2, arms = 1)
        store.caseRecord(id, 0, """{"problem":"p0","kind":"satisfy","feasible":true}""")
        store.caseRecord(id, 1, """{"problem":"p1","kind":"satisfy","feasible":true}""")
        val proof = (1..2000).joinToString(" ") { if (it % 2 == 0) "x$it" else "~x$it" }
        val check = com.eignex.lab.checker.LabCheck(
            policy = com.eignex.lab.checker.Policies.OPB,
            state = com.eignex.lab.checker.LabCheck.VALID,
            reason = "VeriPB accepted the assignment",
            checker = "veripb",
            inputs = listOf(com.eignex.lab.checker.CheckedInput("/tmp/point.pbp", "a".repeat(64), "sol $proof;\n")),
        ).json()
        // Case 0 stored uncompressed as an earlier release did; case 1 written through caseCheck.
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("UPDATE cases SET lab_check = ? WHERE job_id = ? AND idx = 0").use {
                it.setString(1, check); it.setLong(2, id); it.executeUpdate()
            }
        }
        store.plans.caseCheck(id, 1, check)

        fun rawCheck(idx: Int): String = DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("SELECT lab_check FROM cases WHERE job_id = ? AND idx = ?").use { s ->
                s.setLong(1, id); s.setInt(2, idx)
                s.executeQuery().use { r -> r.next(); r.getString(1) }
            }
        }
        assertTrue(rawCheck(1).startsWith(StoredChecks.PREFIX))
        assertTrue(rawCheck(1).length < check.length / 4, "${check.length} -> ${rawCheck(1).length}")

        store.maintenance.restartCompaction(StoredRecords.VERSION)
        DbCompaction(store, { Long.MAX_VALUE }, { false }, log = {}, pauseMs = 0).migrate()
        assertTrue(rawCheck(0).startsWith(StoredChecks.PREFIX))

        for (case in store.plans.cases(id)) {
            assertEquals(Json.parseToJsonElement(check), case.record?.jsonObject?.get("labCheck"))
        }
        for (case in store.plans.scoringCases(id)) {
            assertEquals(Json.parseToJsonElement(check), case.record?.jsonObject?.get("labCheck"))
        }
    }

    @Test
    fun `provenances split distribution and drop orphans only when idle`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val keptJob = experiment(store, problems = 1, arms = 1)
        val goneJob = experiment(store, problems = 1, arms = 1)
        val dist = """{"lib/a.jar":"${"1".repeat(64)}","lib/b.jar":"${"2".repeat(64)}"}"""
        val keptProv = """{"distribution":$dist,"runtime":{"vm":"v1"},"runtimeOptions":{"case":"kept"}}"""
        val goneProv = """{"distribution":$dist,"runtime":{"vm":"v2"},"runtimeOptions":{"case":"gone"}}"""
        store.caseRecord(keptJob, 0, """{"kind":"satisfy","feasible":true,"buildProvenance":$keptProv}""")
        store.caseRecord(goneJob, 0, """{"kind":"satisfy","feasible":true,"buildProvenance":$goneProv}""")
        store.finish(keptJob, Status.DONE)
        store.finish(goneJob, Status.DONE)

        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().executeQuery("SELECT provenance FROM provenances").use { r ->
                while (r.next()) assertContains(r.getString(1), "distributionPartRef")
            }
        }
        assertEquals(Json.parseToJsonElement(keptProv), store.plans.cases(keptJob).single().record?.jsonObject?.get("buildProvenance"))

        assertTrue(store.deleteJob(goneJob))
        assertEquals(0, store.plans.dropUnusedProvenances(idle = { false }), "never drops while busy")
        assertEquals(1, store.plans.dropUnusedProvenances(idle = { true }), "drops the deleted job's provenance")
        assertEquals(1, store.plans.dropUnusedProvenanceParts(), "drops the unreferenced runtime part while keeping shared distribution")
        assertEquals(Json.parseToJsonElement(keptProv), store.plans.cases(keptJob).single().record?.jsonObject?.get("buildProvenance"))

        // Skips orphan deletion while any case still has an inline buildProvenance awaiting compaction.
        val unmigrated = experiment(store, problems = 1, arms = 1)
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("UPDATE cases SET record = ? WHERE job_id = ? AND idx = 0").use {
                it.setString(1, """{"kind":"satisfy","feasible":true,"buildProvenance":$goneProv}""")
                it.setLong(2, unmigrated)
                it.executeUpdate()
            }
        }
        store.plans.putProvenance(sha256Hex(goneProv), goneProv)
        assertEquals(0, store.plans.dropUnusedProvenances(idle = { true }), "waits until inline provenances are migrated")
    }

    @Test
    fun `non-idle provenance pruning drops stale orphans while running and preserves recently touched or referenced rows`() {
        val file = testDir("lab").resolve("lab.db")
        val store = Store(file)
        val runningJob = experiment(store, problems = 1, arms = 1)
        val goneJob = experiment(store, problems = 1, arms = 1)
        val keptProv = """{"runtime":{"vm":"kept"}}"""
        val staleOrphanProv = """{"runtime":{"vm":"stale"}}"""
        val freshOrphanProv = """{"runtime":{"vm":"fresh"}}"""
        val touchedOrphanProv = """{"runtime":{"vm":"touched"}}"""
        val refStoredProv = """{"runtime":{"vm":"ref-stored"}}"""
        val staleSha = sha256Hex(staleOrphanProv)
        val freshSha = sha256Hex(freshOrphanProv)
        val touchedSha = sha256Hex(touchedOrphanProv)
        val refStoredSha = sha256Hex(refStoredProv)

        store.caseRecord(runningJob, 0, """{"kind":"satisfy","feasible":true,"buildProvenance":$keptProv}""")
        store.caseRecord(goneJob, 0, """{"kind":"satisfy","feasible":true,"buildProvenance":$staleOrphanProv}""")
        store.finish(goneJob, Status.DONE)
        assertTrue(store.deleteJob(goneJob))

        // Active RUNNING job and live session exist; strict idle mode cannot run, but grace-period mode can.
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().execute("UPDATE jobs SET status = 'RUNNING', running_since = 1000 WHERE id = $runningJob")
        }
        store.plans.putProvenance(freshSha, freshOrphanProv)
        store.plans.putProvenance(touchedSha, touchedOrphanProv)
        store.plans.putProvenance(refStoredSha, refStoredProv)

        val nowMs = System.currentTimeMillis()
        val oldMs = nowMs - 3 * MS_PER_DAY
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.prepareStatement("UPDATE provenances SET touched_at = ? WHERE sha IN (?, ?, ?)").use { s ->
                s.setLong(1, oldMs)
                s.setString(2, staleSha)
                s.setString(3, touchedSha)
                s.setString(4, refStoredSha)
                s.executeUpdate()
            }
        }

        // Confirming presence via hasProvenance refreshes touched_at for in-flight workers.
        assertTrue(store.plans.hasProvenance(touchedSha))
        // Writing a pre-compacted record carrying buildProvenanceRef also refreshes touched_at.
        val refJob = experiment(store, problems = 1, arms = 1)
        store.caseRecord(refJob, 0, """{"kind":"satisfy","feasible":true,"buildProvenanceRef":"$refStoredSha"}""")
        store.finish(refJob, Status.DONE)
        assertTrue(store.deleteJob(refJob))

        assertEquals(0, store.plans.dropUnusedProvenances(idle = { true }), "strict idle mode skips while a job runs")
        assertEquals(1, store.plans.dropUnusedProvenances(idle = { true }, graceMs = MS_PER_DAY), "drops only the stale unreferenced orphan")
        assertFalse(store.plans.hasProvenance(staleSha), "stale orphan was removed")
        assertTrue(store.plans.hasProvenance(freshSha), "fresh orphan inside grace window stays")
        assertTrue(store.plans.hasProvenance(touchedSha), "provenance refreshed by hasProvenance stays")
        assertTrue(store.plans.hasProvenance(refStoredSha), "provenance refreshed by buildProvenanceRef write stays")
        assertEquals(Json.parseToJsonElement(keptProv), store.plans.cases(runningJob).single().record?.jsonObject?.get("buildProvenance"))
    }

    @Test
    fun `checks above the decoding limit stay uncompressed`() {
        val payload = "{\"v\":\"${"a".repeat(5000)}\"}"
        assertNotNull(StoredChecks.compact(payload, maxBytes = 10_000))
        assertNull(StoredChecks.compact(payload, maxBytes = 4096))
    }
}
