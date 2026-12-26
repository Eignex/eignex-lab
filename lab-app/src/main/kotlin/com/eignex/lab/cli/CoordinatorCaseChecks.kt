package com.eignex.lab.cli

import com.eignex.lab.analysis.*
import com.eignex.lab.domain.*
import com.eignex.lab.execution.*
import com.eignex.lab.reference.*
import com.eignex.lab.store.*

import kotlinx.serialization.json.Json
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The coordinator's check of each finished case, the reconciler's `checkCase`: one check at a time on a thread of its
 * own, at most [MAX_PENDING] waiting, so a pass never blocks on a checker. A reference arm's case records its reference
 * instead of being checked. [check] answers null until a case's check is done, and [checked] wakes the reconciler then.
 */
internal class CoordinatorCaseChecks(
    private val store: Store,
    private val checks: CaseChecks,
    /** Appends a line to a job's setup log. */
    private val log: (Long, String) -> Unit,
    private val checked: () -> Unit,
) : AutoCloseable {
    private enum class JobCheckPolicy { NOT_REQUIRED, ALL_ASYNC, MIXED }

    private val pool = Executors.newSingleThreadExecutor { task -> Thread(task, "nomad-source-checks").apply { isDaemon = true } }
    private val pending = ConcurrentHashMap<Pair<Long, Int>, Future<String>>()
    private val inFlight = AtomicInteger(0)
    private val lastWakeNs = AtomicLong(0L)
    private val jobPolicies = object : LinkedHashMap<Long, JobCheckPolicy>(POLICY_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, JobCheckPolicy>) = size > POLICY_CACHE_SIZE
    }

    fun check(job: Long, index: Int): String? {
        val key = job to index
        // Always harvest already-submitted checks first, with zero database work, even while the queue is full.
        pending[key]?.let { existing ->
            return harvest(job, index, key, existing)
        }
        val policy = policyOf(job)
        if (policy == JobCheckPolicy.NOT_REQUIRED) return "not-required"
        if (policy == JobCheckPolicy.MIXED) {
            val (_, arm) = store.plans.caseOf(job, index) ?: error("case missing")
            if (arm.values["backend"] != REFERENCE_BACKEND && !ValidationRequest.requested(store.jobHeader(job)?.experiment, arm.values)) {
                return "not-required"
            }
        }
        // Bound unfinished work rather than total map entries so higher-priority jobs observed first on the next pass
        // can claim slots freed by finished checks before lower-priority jobs harvest and refill them.
        if (pending.size >= MAX_PENDING * 2 || inFlight.get() >= MAX_PENDING) return null
        val future = pending.computeIfAbsent(key) {
            inFlight.incrementAndGet()
            val task = object : FutureTask<String>(Callable {
                val (problem, arm) = store.plans.caseOf(job, index) ?: error("case missing")
                if (arm.values["backend"] == REFERENCE_BACKEND) {
                    record(job, index, problem)
                    "not-required"
                } else {
                    checks.check(job, index, problem)?.json() ?: "unchecked: no applicable source checker"
                }
            }) {
                override fun done() {
                    val remaining = inFlight.decrementAndGet()
                    val nowNs = System.nanoTime()
                    val prevNs = lastWakeNs.get()
                    if (remaining == 0 || remaining == MAX_PENDING / 2 ||
                        (nowNs - prevNs >= WAKE_COALESCE_NS && lastWakeNs.compareAndSet(prevNs, nowNs))) {
                        lastWakeNs.set(nowNs)
                        checked()
                    }
                }
            }
            try {
                pool.execute(task)
            } catch (failure: Throwable) {
                inFlight.decrementAndGet()
                throw failure
            }
            task
        }
        return harvest(job, index, key, future)
    }

    private fun harvest(job: Long, index: Int, key: Pair<Long, Int>, future: Future<String>): String? {
        if (!future.isDone) return null
        return try {
            future.get()
        } catch (failure: ExecutionException) {
            if (failure.cause is SharedCheckInputUnavailable) return null
            val detail = "unchecked: source checker failed (${failure.cause?.javaClass?.simpleName})"
            log(job, "case $index: $detail")
            detail
        } finally {
            pending.remove(key, future)
        }
    }

    private fun policyOf(job: Long): JobCheckPolicy {
        synchronized(jobPolicies) { jobPolicies[job] }?.let { return it }
        val arms = store.plans.arms(job)
        if (arms.isEmpty()) return JobCheckPolicy.MIXED
        val experiment = store.jobHeader(job)?.experiment
        val asyncFlags = arms.map { planned ->
            planned.arm.values["backend"] == REFERENCE_BACKEND || ValidationRequest.requested(experiment, planned.arm.values)
        }
        val policy = when {
            asyncFlags.all { !it } -> JobCheckPolicy.NOT_REQUIRED
            asyncFlags.all { it } -> JobCheckPolicy.ALL_ASYNC
            else -> JobCheckPolicy.MIXED
        }
        synchronized(jobPolicies) { jobPolicies[job] = policy }
        return policy
    }

    /** Stop checking: a check under way is interrupted and none waiting starts. */
    override fun close() { pool.shutdownNow() }

    /** A reference arm's case: its result becomes the problem's reference row. */
    private fun record(job: Long, index: Int, problem: Problem) {
        if (problem.collection.isEmpty()) return
        val text = store.plans.caseRecordText(job, index) ?: return
        val reference = References.of(Json.parseToJsonElement(text)) ?: return
        store.references.put(listOf(problem.referenceKey to reference), "lab:$job")
    }

    private companion object {
        const val MAX_PENDING = 64
        const val POLICY_CACHE_SIZE = 256
        const val WAKE_COALESCE_NS = 500_000_000L
    }
}
