package com.eignex.lab

import com.eignex.lab.cli.*
import com.eignex.lab.domain.*
import com.eignex.lab.nomad.*
import com.eignex.lab.util.*

import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.*

class NomadCoordinatorTest {
    private val root = testDir("nomad-coordinator")
    private val target = NomadQueueTarget(NomadBatchJob("template", NomadPlatform.MAC, "native",
        NomadCpuCapacity(8000, 8), ResourceBudget(1000, 1024), listOf("/releases/fixture/worker")), setOf("arch:arm64"))
    private val config = Config(dataDir = root.resolve("data"), corpusDir = root.resolve("corpus"), minFreeBytes = 0,
        hotTargetFreeBytes = 0, nomadQueueSettings = root.resolve("queue.json").also {
            Files.writeString(it, Json.encodeToString(NomadQueueSettings.serializer(), NomadQueueSettings("release", "http://127.0.0.1:8091", listOf(target))))
        })
    private val port = ServerSocket(0).use { it.localPort }
    private val settings = NomadCoordinatorSettings("https://nomad.invalid:4646", tokenFile = "unused", keyStore = "unused",
        trustStore = "unused", passwordFile = "unused", workerPort = port)

    @AfterTest fun cleanup() { deleteTree(root) }

    @Test fun `the coordinator assembles against a fake Nomad, serves workers and shuts down cleanly`() {
        val nomad = RecordingNomad()
        val connected = mutableListOf<NomadCoordinatorSettings>()
        val coordinator = NomadCoordinator(settings, config) { connected += it; nomad }
        coordinator.use {
            assertEquals(listOf(settings), connected)
            // Without archives or capacity integration, in startup order; no listener before serve.
            assertEquals(listOf("volume-probes", "nomad-volume-health", "nomad-result-journal-status", "nomad-regional-fetch-staging",
                "nomad-admission", "nomad-allocation-cleanup", "nomad-reconcile", "nomad-heartbeats"), it.started.map(Thread::getName))
            assertTrue(Files.isRegularFile(config.dataDir.resolve("nomad/coordinator-heartbeats.json")))
            assertTrue(it.started.all(Thread::isAlive))
            assertFailsWith<IOException> { Socket("127.0.0.1", port).close() }

            it.serve(wait = false)
            val response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/")).GET().build(),
                HttpResponse.BodyHandlers.discarding())
            assertEquals(404, response.statusCode())
        }
        assertTrue(coordinator.started.none(Thread::isAlive), coordinator.started.filter(Thread::isAlive).joinToString { it.name })
        assertFailsWith<IOException> { Socket("127.0.0.1", port).close() }
        // The journal gave up its ownership: the next coordinator over the same data starts.
        NomadCoordinator(settings, config) { nomad }.close()
    }

    @Test fun `the coordinator still boots under a low-disk hold so archivers can reclaim space`() {
        val nomad = RecordingNomad()
        val archive = Files.createDirectories(root.resolve("jobs-archive"))
        val lowDisk = config.copy(minFreeBytes = Long.MAX_VALUE, hotTargetFreeBytes = Long.MAX_VALUE, jobsArchive = archive)
        val coordinator = NomadCoordinator(settings, lowDisk) { nomad }
        coordinator.use {
            assertTrue(it.started.any { t -> t.name == "nomad-job-archive" && t.isAlive })
            assertTrue(Files.isRegularFile(lowDisk.dataDir.resolve("nomad/coordinator-heartbeats.json")))
        }
    }

    @Test fun `the coordinator still boots when an archive volume is unmounted`() {
        val nomad = RecordingNomad()
        val volumes = root.resolve("volumes")
        val unmountedArchive = config.copy(volumesRoot = volumes, jobsArchive = volumes.resolve("Ros/jobs"))
        val coordinator = NomadCoordinator(settings, unmountedArchive) { nomad }
        coordinator.use {
            assertTrue(it.started.any { t -> t.name == "nomad-job-archive" && t.isAlive })
            assertFalse(Files.exists(volumes))
        }
    }
}
