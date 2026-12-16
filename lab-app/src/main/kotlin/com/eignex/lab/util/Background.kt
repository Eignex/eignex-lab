package com.eignex.lab.util

/**
 * Keeping the lab's own work off the cores the solves run on. On macOS a background process is confined to the
 * efficiency cores, which leaves the performance cores to the cases; elsewhere it gets the lowest priority. Only work
 * that runs beside cases goes here, never the runner itself: the cases it starts would inherit the policy.
 */
object Background {
    private val mac = System.getProperty("os.name").orEmpty().startsWith("Mac")

    /** The prefix that runs a command in the background. */
    val prefix: List<String> = if (mac) listOf(TASKPOLICY, "-b") else listOf("nice", "-n", "19")
    private const val TASKPOLICY = "/usr/sbin/taskpolicy"

    /** A worker's build command: on macOS at utility quality of service, which its children inherit. It ranks below the
     *  cases but still takes performance cores beside them: cases then spent about 80% of their CPU time on performance
     *  cores, against 98% without a build. [prefix] keeps a build off those cores, at about a fifth of its speed. A cloud worker's container has its own CPU quota, so its builds run as they are. */
    fun build(command: List<String>, onMac: Boolean = mac): List<String> =
        if (onMac) listOf(TASKPOLICY, "-c", "utility") + command else command

    /** Put this process in the background, as the API does: a page reading every case of a run competes with the
     *  solves otherwise. */
    fun self() {
        val pid = ProcessHandle.current().pid().toString()
        val cmd = if (mac) listOf(TASKPOLICY, "-b", "-p", pid) else listOf("renice", "-n", "19", "-p", pid)
        runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start().waitFor() }
            .onFailure { println("could not move to the background: ${it.message}") }
    }
}
