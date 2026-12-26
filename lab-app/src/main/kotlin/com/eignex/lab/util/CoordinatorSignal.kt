package com.eignex.lab.util

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Coalesced wakeups shorten accepted-result handling without adding a second task queue or a busy loop.
 * When [minIntervalMs] > 0, the first wakeup after idle fires immediately (0ms delay), while back-to-back bursty
 * wakeups are coalesced so passes run at most once per [minIntervalMs].
 */
internal class CoordinatorSignal(private val minIntervalMs: Long = 0L, private val nanoTime: () -> Long = System::nanoTime) {
    private val ready = Semaphore(0)
    private var lastReturnedNs = Long.MIN_VALUE

    @Synchronized fun wake() { if (ready.availablePermits() == 0) ready.release() }

    fun await(timeoutMs: Long = 10_000): Boolean {
        if (minIntervalMs > 0L && lastReturnedNs != Long.MIN_VALUE) {
            val elapsedMs = (nanoTime() - lastReturnedNs) / 1_000_000L
            val waitMs = minIntervalMs - elapsedMs
            if (waitMs > 0L) Thread.sleep(waitMs)
        }
        val woken = ready.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)
        lastReturnedNs = nanoTime()
        return woken
    }
}
