package com.eignex.lab

import com.eignex.lab.util.ProcessSupervisor
import com.eignex.lab.util.ProcessTermination
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ProcessSupervisorWriteTest {
    @Test fun `lease callback work is not mistaken for a blocked socket write`() {
        val root = testDir("sup-write")
        val socket = root.resolve("supervisor.sock")
        val service = SupervisorProcess.start(socket, root.resolve("service.err"))
        try {
            var calls = 0
            val exit = ProcessSupervisor(socket).run(listOf("sleep", "8"), root, System.getenv(),
                root.resolve("out"), root.resolve("err"), 20) {
                // Request construction and its initial write finish first. A slow first heartbeat
                // still fits the original 80-second lease and must not consume the socket write budget.
                calls++
                if (calls == 4) Thread.sleep(5500)
                80000
            }
            assertEquals(0, exit)
            assertTrue(calls >= 4)
        } finally {
            service.destroy()
            if (!service.waitFor(10, TimeUnit.SECONDS)) service.destroyForcibly()
        }
    }

    // Also on the macOS runner, where getrusage's figure is in bytes and the launcher's system call number differs.
    @Test fun `a finished command reports its peak resident memory in KiB`() {
        // Another release's supervisor (LAB_TEST_SUPERVISOR) may predate the measurement.
        if (!System.getenv("LAB_TEST_SUPERVISOR").isNullOrBlank()) return
        val root = testDir("sup-peak")
        val socket = root.resolve("supervisor.sock")
        val service = SupervisorProcess.start(socket, root.resolve("service.err"))
        try {
            fun run(argv: List<String>): Pair<Int, ProcessTermination?> {
                var ended: ProcessTermination? = null
                val exit = ProcessSupervisor(socket).run(argv, root, System.getenv(), root.resolve("out"), root.resolve("err"), 60,
                    observeTermination = { ended = it }) { 80000 }
                return exit to ended
            }
            // A child of the command, waited for, holds a 200 MB string: the figure is the largest of the tree.
            val (exit, ended) = run(listOf("bash", "-c", "perl -e 'my \$x = \"a\" x 200_000_000; print length \$x'; exit 3"))
            assertEquals(3, exit)
            val peak = assertNotNull(assertNotNull(ended).maxRssKiB, "the supervisor measured the command")
            assertTrue(peak in 190_000L..8L * 1024 * 1024, "peak $peak KiB")
            val (small, smallEnded) = run(listOf("true"))
            assertEquals(0, small)
            assertTrue(assertNotNull(assertNotNull(smallEnded).maxRssKiB) < peak, "each launch measures its own command")
        } finally {
            service.destroy()
            if (!service.waitFor(10, TimeUnit.SECONDS)) service.destroyForcibly()
        }
    }
}
