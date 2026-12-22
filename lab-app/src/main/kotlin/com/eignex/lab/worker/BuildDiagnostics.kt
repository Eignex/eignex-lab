package com.eignex.lab.worker

import com.eignex.lab.domain.ResourceBudget
import com.eignex.lab.util.ProcessTermination
import java.nio.file.Files
import java.nio.file.Path

/**
 * Bounded, credential-free process and memory diagnostics captured around failed build/preparation commands so job
 * errors and worker logs distinguish container cgroup OOM kills, host memory exhaustion, signals and code failures.
 */
internal object BuildDiagnostics {
    private val DEFAULT_CGROUP: Path = Path.of("/sys/fs/cgroup")
    private val DEFAULT_MEMINFO: Path = Path.of("/proc/meminfo")
    private const val MIB = 1024L * 1024L

    data class CgroupMemoryEvents(val oom: Long, val oomKill: Long, val oomGroupKill: Long)

    data class HostMemory(val totalMiB: Long, val availableMiB: Long, val swapTotalMiB: Long, val swapFreeMiB: Long)

    fun cgroupMemoryEvents(cgroupRoot: Path = DEFAULT_CGROUP): CgroupMemoryEvents? {
        val file = cgroupRoot.resolve("memory.events")
        if (!Files.isRegularFile(file)) return null
        val text = runCatching { Files.readString(file) }.getOrNull() ?: return null
        var oom = 0L
        var oomKill = 0L
        var oomGroupKill = 0L
        var found = false
        for (line in text.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size != 2) continue
            val value = parts[1].toLongOrNull() ?: continue
            when (parts[0]) {
                "oom" -> { oom = value; found = true }
                "oom_kill" -> { oomKill = value; found = true }
                "oom_group_kill" -> { oomGroupKill = value; found = true }
            }
        }
        return if (found) CgroupMemoryEvents(oom, oomKill, oomGroupKill) else null
    }

    /** Positive kernel proof that the cgroup OOM killer ended a process during the bracketed command. */
    fun oomKilled(before: CgroupMemoryEvents?, after: CgroupMemoryEvents?): Boolean =
        before != null && after != null && (after.oomKill > before.oomKill || after.oomGroupKill > before.oomGroupKill)

    fun hostMemory(meminfo: Path = DEFAULT_MEMINFO): HostMemory? {
        if (!Files.isRegularFile(meminfo)) return null
        val text = runCatching { Files.readString(meminfo) }.getOrNull() ?: return null
        val values = HashMap<String, Long>()
        for (line in text.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim()
            if (key !in MEMINFO_KEYS) continue
            val kib = line.substring(colon + 1).trim().substringBefore(' ').toLongOrNull() ?: continue
            values[key] = kib
        }
        val total = values["MemTotal"] ?: return null
        val available = values["MemAvailable"] ?: values["MemFree"] ?: return null
        return HostMemory(total / 1024, available / 1024, (values["SwapTotal"] ?: 0L) / 1024, (values["SwapFree"] ?: 0L) / 1024)
    }

    fun signalName(signal: Int): String = when (signal) {
        0 -> "0"
        1 -> "1/SIGHUP"
        2 -> "2/SIGINT"
        3 -> "3/SIGQUIT"
        6 -> "6/SIGABRT"
        7 -> "7/SIGBUS"
        9 -> "9/SIGKILL"
        11 -> "11/SIGSEGV"
        13 -> "13/SIGPIPE"
        15 -> "15/SIGTERM"
        else -> signal.toString()
    }

    fun describe(
        exit: Int,
        termination: ProcessTermination?,
        budget: ResourceBudget? = null,
        heapMiB: Int? = null,
        memoryBefore: CgroupMemoryEvents? = null,
        memoryAfter: CgroupMemoryEvents? = null,
        cgroupRoot: Path = DEFAULT_CGROUP,
        meminfo: Path = DEFAULT_MEMINFO,
    ): String {
        val fields = mutableListOf<String>()
        termination?.signal?.let { fields += "signal=${signalName(it)}" }
        budget?.let { fields += "budget=${it.memoryMiB} MiB" }
        heapMiB?.let { fields += "heap=$it MiB" }
        termination?.maxRssKiB?.let { kib -> fields += "maxRss=${(kib + 1023) / 1024} MiB" }
        readCgroupBytes(cgroupRoot.resolve("memory.max"))?.let { fields += "cgroupLimit=$it" }
        readCgroupBytes(cgroupRoot.resolve("memory.peak"))?.let { fields += "cgroupPeak=$it" }
        readCgroupBytes(cgroupRoot.resolve("memory.current"))?.let { fields += "cgroupCurrent=$it" }
        if (memoryAfter != null) {
            fun counter(total: Long, prior: Long?): String {
                val delta = if (prior != null) (total - prior).coerceAtLeast(0) else 0L
                return if (delta > 0) "+$delta/$total" else total.toString()
            }
            val oomDelta = if (memoryBefore != null) (memoryAfter.oom - memoryBefore.oom).coerceAtLeast(0) else 0L
            if (memoryAfter.oom > 0 || oomDelta > 0) fields += "cgroupOom=${counter(memoryAfter.oom, memoryBefore?.oom)}"
            fields += "cgroupOomKill=${counter(memoryAfter.oomKill, memoryBefore?.oomKill)}"
            val groupDelta = if (memoryBefore != null) (memoryAfter.oomGroupKill - memoryBefore.oomGroupKill).coerceAtLeast(0) else 0L
            if (memoryAfter.oomGroupKill > 0 || groupDelta > 0) fields += "cgroupOomGroupKill=${counter(memoryAfter.oomGroupKill, memoryBefore?.oomGroupKill)}"
        }
        hostMemory(meminfo)?.let { host ->
            fields += "hostMem=${host.availableMiB}/${host.totalMiB} MiB avail"
            if (host.swapTotalMiB > 0) fields += "hostSwap=${host.swapFreeMiB}/${host.swapTotalMiB} MiB free"
        }
        return if (fields.isEmpty()) "exit $exit" else "exit $exit (${fields.joinToString(", ")})"
    }

    private fun readCgroupBytes(file: Path): String? {
        if (!Files.isRegularFile(file)) return null
        val text = runCatching { Files.readString(file).trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        if (text == "max") return "max"
        val bytes = text.toLongOrNull() ?: return null
        return "${bytes / MIB} MiB"
    }

    private val MEMINFO_KEYS = setOf("MemTotal", "MemAvailable", "MemFree", "SwapTotal", "SwapFree")
}
