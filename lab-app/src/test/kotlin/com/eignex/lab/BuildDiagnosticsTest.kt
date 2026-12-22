package com.eignex.lab

import com.eignex.lab.domain.ResourceBudget
import com.eignex.lab.util.ProcessTermination
import com.eignex.lab.util.deleteTree
import com.eignex.lab.worker.BuildDiagnostics
import java.nio.file.Files
import kotlin.test.*

class BuildDiagnosticsTest {
    @Test fun `cgroup memory events detect oom kills occurring during a build`() {
        val cgroup = testDir("build-diagnostics-cgroup")
        try {
            assertNull(BuildDiagnostics.cgroupMemoryEvents(cgroup))
            Files.writeString(cgroup.resolve("memory.events"), "low 0\nhigh 0\nmax 4\noom 1\noom_kill 1\noom_group_kill 0\n")
            val before = BuildDiagnostics.cgroupMemoryEvents(cgroup)
            assertEquals(BuildDiagnostics.CgroupMemoryEvents(1, 1, 0), before)
            assertFalse(BuildDiagnostics.oomKilled(before, before))
            assertFalse(BuildDiagnostics.oomKilled(null, before))

            Files.writeString(cgroup.resolve("memory.events"), "low 0\nhigh 0\nmax 5\noom 2\noom_kill 2\noom_group_kill 0\n")
            val afterKill = BuildDiagnostics.cgroupMemoryEvents(cgroup)
            assertTrue(BuildDiagnostics.oomKilled(before, afterKill))

            Files.writeString(cgroup.resolve("memory.events"), "low 0\nhigh 0\nmax 5\noom 1\noom_kill 1\noom_group_kill 1\n")
            val afterGroupKill = BuildDiagnostics.cgroupMemoryEvents(cgroup)
            assertTrue(BuildDiagnostics.oomKilled(before, afterGroupKill))
        } finally { deleteTree(cgroup) }
    }

    @Test fun `host memory reads proc meminfo with MemAvailable fallback and optional swap`() {
        val dir = testDir("build-diagnostics-meminfo")
        try {
            val missing = dir.resolve("missing")
            assertNull(BuildDiagnostics.hostMemory(missing))

            val full = dir.resolve("meminfo-full")
            Files.writeString(full, """
                MemTotal:       16384000 kB
                MemFree:         2048000 kB
                MemAvailable:   10485760 kB
                SwapTotal:       2097152 kB
                SwapFree:        1048576 kB
            """.trimIndent())
            assertEquals(BuildDiagnostics.HostMemory(16000, 10240, 2048, 1024), BuildDiagnostics.hostMemory(full))

            val noAvailable = dir.resolve("meminfo-fallback")
            Files.writeString(noAvailable, "MemTotal: 8388608 kB\nMemFree: 1048576 kB\n")
            assertEquals(BuildDiagnostics.HostMemory(8192, 1024, 0, 0), BuildDiagnostics.hostMemory(noAvailable))
        } finally { deleteTree(dir) }
    }

    @Test fun `describe formats exit signal, container cgroup limits, oom deltas and host memory`() {
        val dir = testDir("build-diagnostics-describe")
        try {
            val cgroup = Files.createDirectories(dir.resolve("cgroup"))
            Files.writeString(cgroup.resolve("memory.max"), "${4096L * 1024 * 1024}\n")
            Files.writeString(cgroup.resolve("memory.peak"), "${4095L * 1024 * 1024}\n")
            Files.writeString(cgroup.resolve("memory.current"), "${312L * 1024 * 1024}\n")
            val meminfo = dir.resolve("meminfo")
            Files.writeString(meminfo, "MemTotal: 15728640 kB\nMemAvailable: 11509760 kB\nSwapTotal: 0 kB\nSwapFree: 0 kB\n")

            val before = BuildDiagnostics.CgroupMemoryEvents(0, 0, 0)
            val after = BuildDiagnostics.CgroupMemoryEvents(1, 1, 0)
            val text = BuildDiagnostics.describe(
                exit = 1,
                termination = ProcessTermination(exitCode = 1, signal = 0, runTimedOut = false, maxRssKiB = 2890L * 1024),
                budget = ResourceBudget(2000, 4096),
                heapMiB = 2457,
                memoryBefore = before,
                memoryAfter = after,
                cgroupRoot = cgroup,
                meminfo = meminfo,
            )
            assertEquals(
                "exit 1 (signal=0, budget=4096 MiB, heap=2457 MiB, maxRss=2890 MiB, cgroupLimit=4096 MiB, cgroupPeak=4095 MiB, cgroupCurrent=312 MiB, cgroupOom=+1/1, cgroupOomKill=+1/1, hostMem=11240/15360 MiB avail)",
                text,
            )

            // Unlimited cgroup and killed by SIGKILL without Linux meminfo.
            Files.writeString(cgroup.resolve("memory.max"), "max\n")
            Files.delete(cgroup.resolve("memory.peak"))
            Files.delete(cgroup.resolve("memory.current"))
            val signalled = BuildDiagnostics.describe(
                exit = 137,
                termination = ProcessTermination(exitCode = 137, signal = 9, runTimedOut = false, maxRssKiB = null),
                budget = ResourceBudget(2000, 4096),
                heapMiB = null,
                memoryBefore = before,
                memoryAfter = before,
                cgroupRoot = cgroup,
                meminfo = dir.resolve("absent-meminfo"),
            )
            assertEquals("exit 137 (signal=9/SIGKILL, budget=4096 MiB, cgroupLimit=max, cgroupOomKill=0)", signalled)
        } finally { deleteTree(dir) }
    }
}
