package com.eignex.lab.web

import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.checker.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.nomad.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*
import com.eignex.lab.worker.*

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files

/** Run [block], which reads the store or the disk, on the IO dispatcher, off the call's own threads. */
internal suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

/** What the queue page shows ([indexPage]). */
internal class IndexView(
    val active: List<Job>,
    val schedules: List<Schedule>,
    val history: List<Job>,
    val before: Long?,
    val name: String?,
    val run: Long?,
    val hosts: Map<Long, List<HostProgress>>,
    val nodes: Map<Long, List<JobNode>>,
    val parallelism: Map<Long, JobParallelism>,
    val free: Long?,
    val held: String?,
    val nativeUpdatePending: Boolean = false,
)

/** What the disk page shows ([diskPage]). */
internal class DiskView(
    val disk: DiskReport?,
    val freeBytes: Long,
    val holds: List<Hold>,
    val database: DatabaseReport?,
    val volumes: List<VolumeReport>,
    val held: String?,
)

/**
 * What each page shows, read in one place, which every route calls on the IO dispatcher ([io]): the store, the caches,
 * and the files of the jobs volume, but only while it answers ([Volumes.jobFiles]). A page's renderer only formats
 * what it is given.
 */
internal class PageQueries(
    private val config: Config,
    private val store: Store,
    private val pageStorage: PageStorage,
    private val disk: DiskUsage,
    private val capacitySettings: FileCache<CapacitySettings>,
) {

    fun index(before: Long?, name: String?, run: Long? = null): IndexView {
        val active = store.active(withCommands = false)
        val history = if (run != null) store.jobsInRun(run, withCommands = false)
            else store.jobs(PAGE_SIZE, before, name, withCommands = false)
        val storage = pageStorage.latest
        val nomadIds = active.filter { it.runsOnNomad }.map { it.id }
        return IndexView(
            active, store.schedules.all(), history, before, name, run,
            store.hostProgress(active.filter { it.status == Status.RUNNING }.map { it.id }),
            jobNodes(config.status, store, nomadIds, capacitySettings.get()),
            store.execution.parallelism(nomadIds),
            storage.free, storage.held, Files.exists(config.nativeYield),
        )
    }

    fun disk() = DiskView(
        disk.latest, freeBytes(config.dataDir), store.holds.active(),
        runCatching { store.maintenance.database() }.getOrNull(), Volumes.report(config.paths), runCatching { Volumes.hold(config.paths, config.minFreeBytes) }.getOrNull(),
    )

}
