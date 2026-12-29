package com.eignex.lab.util

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.atomic.AtomicBoolean

/** POSIX record locks belong to the process: closing ANY descriptor for a file releases its locks.
 * Reserve its canonical path before opening, so a same-process probe never opens/closes a second descriptor.
 * Keep that reservation until the owning descriptor is closed, including between unlock and close.
 * Shared reader locks share one in-process descriptor and OS `F_RDLCK`, so concurrent readers across threads and
 * processes proceed in parallel while exclusive locks (such as eviction sweeps) see the OS lock and back off. */
internal class ProcessFilePin private constructor(private val path: Path, private val shared: Boolean) : AutoCloseable {
    private val closed = AtomicBoolean()
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val state = synchronized(states) { states[path]?.also { it.active++ } } ?: return
        try {
            synchronized(state) {
                if (shared) {
                    state.sharedCount--
                    if (state.sharedCount > 0) return
                } else {
                    state.exclusive = false
                }
                val lock = state.lock; val channel = state.channel
                state.lock = null; state.channel = null
                try { lock?.release() } finally { channel?.close() }
            }
        } finally {
            synchronized(states) {
                state.active--
                if (state.active == 0 && !state.exclusive && state.sharedCount == 0) states.remove(path)
            }
        }
    }
    companion object {
        private class State {
            var exclusive = false
            var sharedCount = 0
            var channel: FileChannel? = null
            var lock: FileLock? = null
            var active = 0
        }
        private val states = HashMap<Path, State>()

        private inline fun <T> withState(path: Path, action: (Path, State) -> T): T {
            val key = path.parent.toRealPath().resolve(path.fileName)
            val state = synchronized(states) { states.getOrPut(key) { State() }.also { it.active++ } }
            return try {
                synchronized(state) { action(key, state) }
            } finally {
                synchronized(states) {
                    state.active--
                    if (state.active == 0 && !state.exclusive && state.sharedCount == 0) states.remove(key)
                }
            }
        }

        fun tryLock(path: Path): ProcessFilePin? = withState(path) { key, state ->
            if (state.exclusive || state.sharedCount > 0) return@withState null
            var channel: FileChannel? = null
            try {
                channel = FileChannel.open(key, CREATE, WRITE, NOFOLLOW_LINKS)
                val lock = channel.tryLock()
                if (lock != null) {
                    state.exclusive = true; state.channel = channel; state.lock = lock
                    return@withState ProcessFilePin(key, shared = false)
                }
                channel.close()
                null
            } catch (failure: Exception) {
                channel?.close()
                throw failure
            }
        }

        fun trySharedLock(path: Path): ProcessFilePin? = withState(path) { key, state ->
            if (state.exclusive) return@withState null
            if (state.sharedCount > 0) {
                state.sharedCount++
                return@withState ProcessFilePin(key, shared = true)
            }
            var channel: FileChannel? = null
            try {
                channel = FileChannel.open(key, CREATE, READ, WRITE, NOFOLLOW_LINKS)
                val lock = channel.tryLock(0L, Long.MAX_VALUE, true)
                if (lock != null) {
                    state.sharedCount = 1; state.channel = channel; state.lock = lock
                    return@withState ProcessFilePin(key, shared = true)
                }
                channel.close()
                null
            } catch (failure: Exception) {
                channel?.close()
                throw failure
            }
        }

        /** Wait for [path]'s exclusive pin, calling [checkActive] before each try and sleeping [pollMs] between them,
         * and return it held; [onWaited] gets the milliseconds spent sleeping. */
        inline fun await(path: Path, checkActive: () -> Unit = {}, pollMs: Long = 10, onWaited: (Long) -> Unit = {}): ProcessFilePin {
            var waitingNanos = 0L
            while (true) {
                checkActive()
                tryLock(path)?.let { onWaited(waitingNanos / 1_000_000); return it }
                val waitingAt = System.nanoTime(); Thread.sleep(pollMs); waitingNanos += System.nanoTime() - waitingAt
            }
        }

        /** Wait for [path]'s shared reader pin, calling [checkActive] before each try and sleeping [pollMs] between them,
         * and return it held; [onWaited] gets the milliseconds spent sleeping. */
        inline fun awaitShared(path: Path, checkActive: () -> Unit = {}, pollMs: Long = 10, onWaited: (Long) -> Unit = {}): ProcessFilePin {
            var waitingNanos = 0L
            while (true) {
                checkActive()
                trySharedLock(path)?.let { onWaited(waitingNanos / 1_000_000); return it }
                val waitingAt = System.nanoTime(); Thread.sleep(pollMs); waitingNanos += System.nanoTime() - waitingAt
            }
        }

        /** Run [action] holding [path]'s exclusive pin, waiting for it as [await] does; [onWaited] runs under the pin first. */
        inline fun <T> withLock(path: Path, checkActive: () -> Unit = {}, pollMs: Long = 10, onWaited: (Long) -> Unit = {}, action: () -> T): T {
            var waited = 0L
            return await(path, checkActive, pollMs) { waited = it }.use { onWaited(waited); action() }
        }

        /** Run [action] holding [path]'s shared reader pin, waiting for it as [awaitShared] does; [onWaited] runs under the pin first. */
        inline fun <T> withSharedLock(path: Path, checkActive: () -> Unit = {}, pollMs: Long = 10, onWaited: (Long) -> Unit = {}, action: () -> T): T {
            var waited = 0L
            return awaitShared(path, checkActive, pollMs) { waited = it }.use { onWaited(waited); action() }
        }
    }
}
