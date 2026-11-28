package com.eignex.lab

import com.eignex.lab.util.withFileLock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.*

class FileLockTest {
    private fun probe(path: Path): Int {
        // Another process sees the OS lock itself, not this JVM's overlapping-lock table.
        val process = ProcessBuilder(LockFixture.command("probe", path.toString())).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "lock probe timed out")
        return process.exitValue()
    }

    private fun <T> inTemp(block: (Path) -> T): T {
        val root = Files.createTempDirectory("file-lock")
        try { return block(root) } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `threads of one process take the lock one at a time`() = inTemp { root ->
        val lock = root.resolve("shared.lock")
        val active = AtomicInteger(); val most = AtomicInteger(); val entered = AtomicInteger()
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val workers = (1..8).map {
            thread {
                try {
                    repeat(20) {
                        withFileLock(lock) {
                            most.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                            entered.incrementAndGet(); Thread.sleep(1)
                            active.decrementAndGet()
                        }
                    }
                } catch (failure: Throwable) { failures += failure }
            }
        }
        workers.forEach { it.join(30_000) }
        assertTrue(failures.isEmpty(), failures.joinToString())
        assertEquals(160, entered.get())
        assertEquals(1, most.get())
    }

    @Test fun `the lock file is created, held from other processes while the block runs, and left in place`() = inTemp { root ->
        val lock = root.resolve("held.lock")
        assertEquals("result", withFileLock(lock) {
            assertTrue(Files.exists(lock))
            assertEquals(LockFixture.HELD, probe(lock))
            "result"
        })
        assertTrue(Files.exists(lock))
        assertEquals(0, probe(lock))
    }

    @Test fun `a failing block releases the lock and its exception propagates`() = inTemp { root ->
        val lock = root.resolve("failing.lock")
        val failure = assertFailsWith<IllegalStateException> { withFileLock(lock) { error("block failed") } }
        assertEquals("block failed", failure.message)
        assertEquals(0, probe(lock))
        val other = AtomicBoolean()
        thread { withFileLock(lock) { other.set(true) } }.join(10_000)
        assertTrue(other.get(), "another thread takes the lock after the failure")
    }

    @Test fun `it waits for a lock another process holds`() = inTemp { root ->
        val lock = root.resolve("contended.lock")
        val holder = LockFixture.start("hold", lock.toString())
        try {
            assertEquals("ready", holder.inputStream.bufferedReader().readLine())
            val entered = CountDownLatch(1)
            val waiter = thread { withFileLock(lock) { entered.countDown() } }
            assertFalse(entered.await(300, TimeUnit.MILLISECONDS), "the lock is taken while another process holds it")
            holder.outputStream.close()
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the lock is taken once the other process releases it")
            waiter.join(10_000)
        } finally {
            holder.destroyForcibly()
        }
    }

    @Test fun `a caller's own monitor serializes callers that share it`() = inTemp { root ->
        val monitor = Any()
        val inside = CountDownLatch(1); val release = CountDownLatch(1); val second = CountDownLatch(1)
        val first = thread { withFileLock(root.resolve("a.lock"), monitor) { inside.countDown(); release.await() } }
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        val other = thread { withFileLock(root.resolve("b.lock"), monitor) { second.countDown() } }
        assertFalse(second.await(200, TimeUnit.MILLISECONDS), "a different file behind the same monitor waits")
        release.countDown()
        assertTrue(second.await(10, TimeUnit.SECONDS))
        first.join(10_000); other.join(10_000)
    }
}
