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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Creating and changing schedules: the checks a scheduled experiment passes before the lab reruns it on every commit. */
class ScheduleService internal constructor(
    private val config: Config,
    private val store: Store,
    private val placement: PlacementPolicy,
    private val trust: (String) -> Trust,
    private val experiments: ExperimentService,
) {

    /** Create the schedule [input] describes; its id. A malformed one is refused as an [IllegalArgumentException]. */
    suspend fun create(input: JsonObject): Long {
        val spec = Json.decodeFromJsonElement(ScheduleSpec.serializer(), scheduleInput(input))
        require(spec.name.isNotBlank() && spec.ref.isNotBlank() && !spec.ref.startsWith("-")) { "name and ref are required" }
        Experiments.requirePlainName(spec.name)
        require(spec.intervalSec == 0L || spec.intervalSec >= MIN_SCHEDULE_SEC) {
            "intervalSec must be 0 (manual) or at least $MIN_SCHEDULE_SEC"
        }
        validate(spec.experiment, spec.shards)
        experiments.requireRef(spec.ref, Repositories.source(spec.experiment.repository), trust(spec.experiment.repository))
        return withContext(Dispatchers.IO) {
            store.schedules.create(spec.name, spec.ref, spec.experiment, spec.intervalSec, spec.shards)
        }
    }

    /** Change schedule [id] as [input] says ([ScheduleUpdate]) atomically in one transaction. */
    fun update(id: Long, input: JsonObject): Action {
        val spec = Json.decodeFromJsonElement(ScheduleUpdate.serializer(), scheduleInput(input))
        spec.name?.let {
            require(it.isNotBlank()) { "name is required" }
            Experiments.requirePlainName(it)
        }
        require(spec.intervalSec == null || spec.intervalSec == 0L || spec.intervalSec >= MIN_SCHEDULE_SEC) {
            "intervalSec must be 0 (manual) or at least $MIN_SCHEDULE_SEC"
        }
        require(spec.nextCheckInSec == null || spec.nextCheckInSec >= 0) { "nextCheckInSec must not be negative" }
        val existing = store.schedules.all().firstOrNull { it.id == id } ?: return Action.Missing("no such schedule")
        val effectiveInterval = spec.intervalSec ?: existing.intervalSec
        require(spec.nextCheckInSec == null || effectiveInterval > 0) {
            "nextCheckInSec cannot be set on a manual schedule"
        }
        val effectiveExperiment = spec.experiment ?: existing.experiment
        val effectiveShards = spec.shards ?: existing.shards
        if (spec.experiment != null || spec.shards != null) validate(effectiveExperiment, effectiveShards)
        val nextCheckAt = spec.nextCheckInSec?.let { System.currentTimeMillis() + it * 1000 }
        return if (store.schedules.update(id, spec.experiment, spec.intervalSec, nextCheckAt, spec.name, spec.shards)) {
            Action.Done("updated")
        } else Action.Missing("no such schedule")
    }

    /** The runner's schedule thread finds it due within seconds; a push hook or relay can call this instead of waiting. */
    fun checkNow(id: Long): Action {
        val schedule = store.schedules.all().firstOrNull { it.id == id } ?: return Action.Missing("no such schedule")
        if (schedule.manual) return Action.Refused("manual schedule has no automatic check; use launch instead")
        return if (store.schedules.checkNow(id)) Action.Accepted("checking") else Action.Missing("no such schedule")
    }

    /** A run now, even at a commit the schedule already ran: what a rerun of an unmoved branch needs. */
    fun launchNow(id: Long): Action = if (store.schedules.launchNow(id)) Action.Accepted("launching") else Action.Missing("no such schedule")

    fun delete(id: Long): Action = if (store.schedules.delete(id)) Action.Done("deleted") else Action.Missing("no such schedule")

    private fun validate(experiment: ExperimentSpec, shards: List<ScheduleShard>) {
        validateExperiment(experiment)
        Experiments.validateShards(experiment, shards)
        for (shard in shards) validateExperiment(Experiments.shard(experiment, shard))
    }

    private fun validateExperiment(experiment: ExperimentSpec) {
        requireDescription(experiment)
        val local = NodeTags.matches(experiment.nodeTags, config.localNodeTags)
        val pinned = !Placement.cloudOptIn(experiment) || Placement.localOnly(experiment, JobOrigin.Submitted(experiment.name))
        require(if (pinned) local else Placement.cloudCoreLimit(experiment, config.workers, cloudSchedule = true) >= Experiments.arms(experiment).maxOf { it.cores }) {
            "the schedule's tags match no allowed worker; omit tags for auto placement or select configured capabilities"
        }
        val coreLimit = placement.coreLimit(experiment)
        Experiments.validate(experiment, coreLimit)
        require(Experiments.arms(experiment).none { "ref" in it.values }) {
            "a scheduled experiment runs every arm at the schedule's ref; drop ref from its configs"
        }
    }

    private companion object {
        const val MIN_SCHEDULE_SEC = 60L
    }
}
