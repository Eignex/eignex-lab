package com.eignex.lab.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import sun.misc.Signal
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText

/**
 * `eignex-lab process-supervisor --socket PATH [--local-lock PATH]`: the same-user native process service, outside
 * Nomad's raw_exec failure boundary, that [ProcessSupervisor] talks to.
 *
 * A private Unix connection owns a tree. EOF, lease expiry, or timeout ends it. A random inherited marker
 * ([MARKER]) finds children that detach and are reparented. PID/start identity is rechecked before every signal. This
 * assumes trusted lab executables preserve their inherited marker; it is not an isolation boundary for hostile code.
 *
 * Each connection sends one JSON line. `{"operation":"reserve","experiment":ID}` holds the host for an experiment
 * (answered `{"reserved":true}` once `--local-lock` is free, then kept by any bytes within 80 s, ended by EOF);
 * otherwise the line is a launch request (`argv`, `directory`, `environment`, `stdout`, `stderr`, `timeoutSec`,
 * `graceMs`, `leaseMs`, `experiment`, optional `runRemainingMs`), followed by newline-delimited remaining lease
 * milliseconds, and answered `{"exitCode":N,"runTimedOut":B,"signal":S,"maxRssKiB":K}` (K null when unmeasured, [LAUNCHER]) or
 * `{"error":...}`.
 *
 * Java can neither start a process in a new session nor tell a signal from an exit code of 128 + N, so every
 * process starts under a small perl launcher ([LAUNCHER]): it calls setsid, sets umask 077, starts the command,
 * waits for it and writes its wait status to a private file. Perl is part of macOS and of the worker image. The
 * socket's lock is a BSD flock held by a perl helper ([FLOCK]), the same lock the earlier Python supervisor took, so
 * the two exclude each other while one replaces the other.
 */
object ProcessSupervisorService {
    const val MARKER = "EIGNEX_PROCESS_OWNER"
    private const val PERL = "/usr/bin/perl"
    private val mac = System.getProperty("os.name").lowercase().startsWith("mac")
    private val privateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    private val privateDirectory = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

    /**
     * Runs ARGV[1..] in a new session with umask 077 and writes its wait status to ARGV[0]: `exit N`, `signal N`, or
     * `exec ERRNO` when it could not start. Terminating signals to the launcher itself do not end it; only the
     * supervisor's SIGKILL does, and then no status is written.
     *
     * Once the command has started and ended, and after its status is written, the launcher writes its peak resident
     * memory in KiB to ARGV[0] + `.rss` ([RSS_SUFFIX]): `getrusage(RUSAGE_CHILDREN)`'s `ru_maxrss`, the largest
     * resident set among the command and the descendants it waited for, as GNU time's `%M` reports it. The command is
     * the launcher's only child, so the figure is that command's alone. Perl reaches getrusage only as a raw system call
     * (117 on macOS, 98 on Linux x86_64, 165 on Linux arm64); `ru_maxrss` follows the two 16-byte timevals as a long,
     * in KiB on Linux and bytes on macOS. Elsewhere, or when the call fails, no file is written. Nothing of this runs
     * while the command does: what it times is unchanged.
     */
    val LAUNCHER = """use strict; use POSIX ();
my ${'$'}status = shift @ARGV;
sub put { my ${'$'}f; open(${'$'}f, '>', "${'$'}_[0].part") and print(${'$'}f "${'$'}_[1]\n") and close(${'$'}f) and rename("${'$'}_[0].part", ${'$'}_[0]); }
sub report { put(${'$'}status, ${'$'}_[0]) }
sub peak {
my %call = (darwin => 117, 'linux x86_64' => 98, 'linux aarch64' => 165);
my ${'$'}n = ${'$'}call{${'$'}^O eq 'darwin' ? 'darwin' : "${'$'}^O " . (POSIX::uname())[4]} or return undef;
local ${'$'}SIG{SYS} = 'IGNORE';
my ${'$'}usage = "\0" x 256;
syscall(${'$'}n, -1, ${'$'}usage) == 0 or return undef;
my ${'$'}rss = unpack('x32 l!', ${'$'}usage);
${'$'}rss > 0 or return undef;
return ${'$'}^O eq 'darwin' ? int((${'$'}rss + 1023) / 1024) : ${'$'}rss;
}
defined(POSIX::setsid()) or do { report("exec " . (${'$'}! + 0)); exit 0 };
umask 077;
pipe(my ${'$'}r, my ${'$'}w) or do { report("exec " . (${'$'}! + 0)); exit 0 };
my ${'$'}pid = fork();
defined ${'$'}pid or do { report("exec " . (${'$'}! + 0)); exit 0 };
if (${'$'}pid == 0) { close ${'$'}r; { exec { ${'$'}ARGV[0] } @ARGV; } syswrite(${'$'}w, ${'$'}! + 0); POSIX::_exit(127); }
close ${'$'}w;
${'$'}SIG{${'$'}_} = sub {} for qw(TERM INT HUP QUIT);
my ${'$'}failed = '';
while (1) { my ${'$'}n = sysread(${'$'}r, my ${'$'}b, 64); if (defined ${'$'}n) { last if ${'$'}n == 0; ${'$'}failed .= ${'$'}b; } elsif (!${'$'}!{EINTR}) { last } }
close ${'$'}r;
my ${'$'}done;
do { ${'$'}done = waitpid(${'$'}pid, 0) } while (${'$'}done == -1 && ${'$'}!{EINTR});
if (${'$'}failed ne '') { report("exec ${'$'}failed") }
elsif (${'$'}? & 127) { report("signal " . (${'$'}? & 127)) }
else { report("exit " . (${'$'}? >> 8)) }
if (${'$'}failed eq '') { my ${'$'}peak = eval { peak() }; put("${'$'}status$RSS_SUFFIX", ${'$'}peak) if defined ${'$'}peak; }
exit 0;
"""

    /** Appended to a launch's status file: the file the launcher writes its command's peak resident memory to. */
    private const val RSS_SUFFIX = ".rss"

    /** Takes an exclusive, non-blocking flock on ARGV[0], prints `ok`, and holds it until its standard input ends. */
    val FLOCK = """use Fcntl qw(:flock); umask 077;
open(my ${'$'}f, '>>', ${'$'}ARGV[0]) or die "${'$'}!\n";
flock(${'$'}f, LOCK_EX | LOCK_NB) or exit 75;
${'$'}| = 1; print "ok\n";
1 while sysread(STDIN, my ${'$'}b, 64);
"""

    fun main(args: List<String>): Int {
        var socket: Path? = null
        var localLock: Path? = null
        var index = 0
        fun usage(message: String): Int {
            System.err.println("usage: eignex-lab process-supervisor --socket SOCKET [--local-lock LOCAL_LOCK]")
            System.err.println("eignex-lab process-supervisor: error: $message")
            return 2
        }
        while (index < args.size) {
            val argument = args[index]
            val (name, inline) = if (argument.startsWith("--") && '=' in argument) argument.substringBefore('=') to argument.substringAfter('=') else argument to null
            val value = inline ?: args.getOrNull(index + 1)
            when (name) {
                "--socket", "--local-lock" -> {
                    if (value == null) return usage("argument $name: expected one argument")
                    if (name == "--socket") socket = Path.of(value) else localLock = Path.of(value)
                    index += if (inline == null) 2 else 1
                }
                else -> return usage("unrecognized arguments: $argument")
            }
        }
        if (socket == null) return usage("the following arguments are required: --socket")
        return try {
            Service(socket.toAbsolutePath(), localLock?.toAbsolutePath()).serve()
        } catch (e: Exception) {
            System.err.println("process-supervisor: ${e.message ?: e.javaClass.simpleName}")
            1
        }
    }

    /** What ended a launched process, as the reply reports it. */
    private data class Ended(val exitCode: Int, val signal: Int)

    private class Blocked : Exception()

    /** One client connection, read and written without blocking the supervisor beyond the waits it asks for. */
    private class Connection(val channel: SocketChannel) : AutoCloseable {
        private val selector = Selector.open()
        private val key: SelectionKey

        init {
            channel.configureBlocking(false)
            key = channel.register(selector, SelectionKey.OP_READ)
        }

        /** Whether the connection has bytes or EOF to read within [timeoutMs] (0: only now). */
        fun readable(timeoutMs: Long): Boolean {
            key.interestOps(SelectionKey.OP_READ)
            val ready = if (timeoutMs <= 0) selector.selectNow() else selector.select(timeoutMs)
            selector.selectedKeys().clear()
            return ready > 0
        }

        /** At most [max] bytes, null at EOF; call when [readable]. */
        fun read(max: Int): ByteArray? {
            val buffer = ByteBuffer.allocate(max)
            val n = channel.read(buffer)
            if (n < 0) return null
            return buffer.array().copyOf(n)
        }

        /** [max] bytes within [timeoutMs], as a blocking recv with a socket timeout would; throws on timeout. */
        fun receive(max: Int, timeoutMs: Long): ByteArray? {
            if (!readable(timeoutMs)) throw java.net.SocketTimeoutException("timed out")
            return read(max)
        }

        fun send(text: String, timeoutMs: Long = 10_000L) {
            val buffer = ByteBuffer.wrap(text.toByteArray())
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (buffer.hasRemaining()) {
                if (channel.write(buffer) == 0) {
                    val leftMs = (deadline - System.nanoTime()) / 1_000_000L
                    if (leftMs <= 0) throw java.net.SocketTimeoutException("supervisor reply write timed out")
                    key.interestOps(SelectionKey.OP_WRITE)
                    selector.select(minOf(100L, leftMs))
                    selector.selectedKeys().clear()
                }
            }
        }

        override fun close() {
            runCatching { key.cancel() }
            runCatching { selector.close() }
            runCatching { channel.close() }
        }
    }

    private class Service(val socket: Path, val localLock: Path?) {
        private val registry = socket.resolveSibling(socket.name + ".owners")
        private val statuses = socket.resolveSibling(socket.name + ".status")
        private val launchLock = Any()
        private val ownerLock = Any()
        @Volatile private var stopping = false
        private val owners = HashMap<String, Int>()
        @Volatile private var cleaningReservations = 0
        private val cleaningLock = java.util.concurrent.locks.ReentrantLock()
        private val cleaningFinished = cleaningLock.newCondition()
        private val experimentMarkers = HashMap<String, String?>()
        private val experimentPgids = HashMap<String, Long>()
        /** Markers whose cleanup failed; fences new launches and holds nativeLock until background/inline recovery succeeds. */
        private val pendingRecovery = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private var nativeChannel: FileChannel? = null
        private var nativeLock: FileLock? = null
        private val ownerFile = localLock?.let { it.resolveSibling(it.name + ".owner") }
        // Referenced for the service's lifetime: its pipe closing would end the helper and release the lock.
        private var flock: Process? = null

        fun serve(): Int {
            Files.createDirectories(socket.parent, privateDirectory)
            // Held for this process's lifetime by a helper whose standard input is this JVM's: it ends with us.
            flock = ProcessBuilder(PERL, "-e", FLOCK, socket.toString() + ".lock")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val answer = flock!!.inputStream.bufferedReader().readLine()
            check(answer == "ok") { "${socket}.lock is held by another supervisor" }
            if (localLock != null) {
                Files.createDirectories(localLock.parent, privateDirectory)
                val channel = FileChannel.open(localLock, setOf(CREATE, WRITE, APPEND), privateFile)
                nativeChannel = channel
                nativeLock = channel.lock()
            }
            if (!registry.exists()) Files.createDirectory(registry, privateDirectory)
            if (!statuses.exists()) Files.createDirectory(statuses, privateDirectory)
            for (record in registry.listDirectoryEntries()) {
                if (record.name.length == 32 && record.name.all { it in "0123456789abcdef" }) {
                    cleanup(record.name)
                    record.deleteIfExists()
                }
            }
            statuses.listDirectoryEntries().forEach { it.deleteIfExists() }
            if (ownerFile != null) {
                ownerFile.deleteIfExists()
                nativeLock?.release(); nativeLock = null
            }
            socket.deleteIfExists()
            for (name in listOf("TERM", "INT")) Signal.handle(Signal(name)) { stopping = true }
            // The socket appears at its path only once it listens, privately: a client that sees it can connect.
            val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
            val listening = socket.resolveSibling(".${UUID.randomUUID().toString().take(8)}")
            server.bind(UnixDomainSocketAddress.of(listening), 64)
            Files.setPosixFilePermissions(listening, PosixFilePermissions.fromString("rwx------"))
            Files.move(listening, socket, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            server.configureBlocking(false)
            val selector = Selector.open()
            server.register(selector, SelectionKey.OP_ACCEPT)
            while (!stopping) {
                if (pendingRecovery.isNotEmpty()) recoverPending()
                selector.select(500)
                selector.selectedKeys().clear()
                val connection = server.accept() ?: continue
                Thread({ serveRequest(connection) }, "supervisor-request").start()
            }
            // A signal only sets the flag: the cleanup happens here, under the launch lock, before exiting at once.
            var allCleaned = true
            synchronized(launchLock) {
                for (record in registry.listDirectoryEntries()) {
                    val pgid = experimentPgids[record.name] ?: pendingRecovery[record.name]?.takeIf { it > 0L }
                    try {
                        cleanup(record.name, pgid = pgid)
                        record.deleteIfExists()
                        pendingRecovery.remove(record.name)
                    } catch (_: Exception) {
                        allCleaned = false
                    }
                }
            }
            if (allCleaned && pendingRecovery.isEmpty()) ownerFile?.deleteIfExists()
            socket.deleteIfExists()
            // Release the socket lock before exiting, as a process's own flock is: a successor started right after
            // this exit must not find the helper still holding it.
            flock?.let { helper -> runCatching { helper.outputStream.close() }; helper.waitFor(5, TimeUnit.SECONDS) }
            Runtime.getRuntime().halt(0)
            return 0
        }

        private fun writeOwnerFile() {
            val file = ownerFile ?: return
            if (!file.exists()) Files.createFile(file, privateFile)
            Files.writeString(file, owners.keys.sorted().joinToString(","))
        }

        /** Called while holding [ownerLock]: release the collective host lock only once all reservations and pending cleanups finish. */
        private fun maybeReleaseNativeLockLocked() {
            if (owners.isEmpty() && cleaningReservations == 0 && pendingRecovery.isEmpty()) {
                try { ownerFile?.deleteIfExists() } catch (_: Exception) {}
                try { nativeLock?.release() } catch (_: Exception) {}
                nativeLock = null
            } else if (ownerFile != null && owners.isNotEmpty()) {
                try { writeOwnerFile() } catch (_: Exception) {}
            }
        }

        /** Wait without holding [launchLock] or [ownerLock] until any in-progress reservation cleanups finish or [deadlineNanos] passes. */
        private fun awaitReservationCleanups(deadlineNanos: Long): Boolean {
            cleaningLock.lock()
            try {
                while (cleaningReservations > 0) {
                    check(!stopping) { "service stopping" }
                    val remainingNs = deadlineNanos - System.nanoTime()
                    if (remainingNs <= 0L) return false
                    cleaningFinished.awaitNanos(minOf(remainingNs, 100_000_000L))
                }
                return true
            } finally {
                cleaningLock.unlock()
            }
        }

        /** Retry any failed process-tree cleanups; returns true only when every pending marker is cleanly recovered. */
        private fun recoverPending(): Boolean {
            if (pendingRecovery.isEmpty()) return true
            var allRecovered = true
            for ((marker, rawPgid) in pendingRecovery.entries.toList()) {
                val pgid = rawPgid.takeIf { it > 0L }
                try {
                    cleanup(marker, pgid = pgid)
                    registry.resolve(marker).deleteIfExists()
                    pendingRecovery.remove(marker, rawPgid)
                } catch (e: Throwable) {
                    allRecovered = false
                    System.err.println("supervisor pending cleanup retry failed: ${e.javaClass.simpleName}")
                    System.err.flush()
                }
            }
            if (pendingRecovery.isEmpty()) {
                synchronized(ownerLock) { maybeReleaseNativeLockLocked() }
            }
            return allRecovered && pendingRecovery.isEmpty()
        }

        private fun reserve(connection: Connection, experiment: Any?) {
            require(experiment is String && experiment.isNotEmpty() && experiment.length <= 80) { "invalid experiment owner" }
            var acquired = false
            try {
                while (!acquired) {
                    synchronized(ownerLock) {
                        if (stopping) return
                        try {
                            if (nativeLock == null && nativeChannel != null) nativeLock = nativeChannel!!.tryLock() ?: throw Blocked()
                            owners[experiment] = (owners[experiment] ?: 0) + 1
                            writeOwnerFile()
                            acquired = true
                        } catch (_: Blocked) {
                        }
                    }
                    if (!acquired && connection.readable(100) && connection.read(64) == null) return
                }
                connection.send("{\"reserved\":true}\n")
                var expiry = System.nanoTime() + 80_000_000_000
                while (System.nanoTime() < expiry && !stopping) {
                    if (connection.readable(500)) {
                        if (connection.read(64) == null) break
                        expiry = System.nanoTime() + 80_000_000_000
                    }
                }
            } finally {
                if (acquired) {
                    var toClean: List<Pair<String, Long?>> = emptyList()
                    var releasingLast = false
                    synchronized(launchLock) {
                        synchronized(ownerLock) {
                            val remainingCount = (owners[experiment] ?: 1) - 1
                            if (remainingCount > 0) {
                                owners[experiment] = remainingCount
                            } else {
                                owners.remove(experiment)
                                toClean = experimentMarkers.entries
                                    .filter { it.value == experiment }
                                    .map { (m, _) -> m to experimentPgids[m] }
                                cleaningLock.lock()
                                try { cleaningReservations++ } finally { cleaningLock.unlock() }
                                releasingLast = true
                                if (ownerFile != null && owners.isNotEmpty()) {
                                    try { writeOwnerFile() } catch (e: Exception) {
                                        System.err.println("supervisor owner file update failed: ${e.javaClass.simpleName}")
                                    }
                                }
                            }
                        }
                    }
                    if (releasingLast) {
                        try {
                            for ((marker, pgid) in toClean) {
                                try {
                                    cleanup(marker, pgid = pgid)
                                } catch (e: Throwable) {
                                    pendingRecovery[marker] = pgid ?: 0L
                                    System.err.println("supervisor reservation cleanup failed: ${e.javaClass.simpleName}")
                                    System.err.flush()
                                }
                            }
                        } finally {
                            synchronized(ownerLock) {
                                cleaningLock.lock()
                                try {
                                    cleaningReservations--
                                    if (cleaningReservations == 0) cleaningFinished.signalAll()
                                } finally {
                                    cleaningLock.unlock()
                                }
                                maybeReleaseNativeLockLocked()
                            }
                        }
                    }
                }
            }
        }

        private fun serveRequest(channel: SocketChannel) {
            val marker = UUID.randomUUID().toString().replace("-", "")
            val status = statuses.resolve(marker)
            var process: Process? = null
            var cleaned = false
            val connection = runCatching { Connection(channel) }.getOrElse { runCatching { channel.close() }; return }
            try {
                val received = ByteArrayOutputStream()
                while (received.toByteArray().indexOf('\n'.code.toByte()) < 0) {
                    val data = connection.receive(65536, 5000) ?: throw java.net.ConnectException("worker disconnected before request")
                    received.write(data)
                    if (received.size() > 1024 * 1024) throw IllegalArgumentException("request too large")
                }
                val bytes = received.toByteArray()
                val newline = bytes.indexOf('\n'.code.toByte())
                val request = Json.parseToJsonElement(String(bytes, 0, newline)).jsonObject
                var pending = bytes.copyOfRange(newline + 1, bytes.size)
                if ((request["operation"] as? JsonPrimitive)?.content == "reserve") {
                    reserve(connection, (request["experiment"] as? JsonPrimitive)?.takeIf { it.isString }?.content)
                    return
                }
                val experiment = (request["experiment"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (nativeChannel != null) synchronized(ownerLock) {
                    require(experiment in owners) { "native execution has no host reservation" }
                }
                val argv = (request["argv"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                require(argv != null && argv.isNotEmpty() && argv.all { it != null && '\u0000' !in it }) { "invalid argv" }
                val requestedTimeout = request.number("timeoutSec")
                require(requestedTimeout > 0 && requestedTimeout <= 604800) { "invalid timeout" }
                val requestedGraceMs = if ("graceMs" in request) request.number("graceMs") else 10000.0
                val runMs = request["runRemainingMs"]?.takeIf { it !is JsonNull }?.let { request.number("runRemainingMs") }
                if (runMs != null) require(runMs > 0 && runMs <= 604800000) { "invalid profile deadline" }
                val environment = (request["environment"] as? JsonObject ?: throw IllegalArgumentException("invalid environment"))
                    .mapValues { (_, value) -> (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("invalid environment") }
                    .plus(MARKER to marker)
                val leaseMs = request.number("leaseMs")
                require(leaseMs > 0 && leaseMs <= 80000) { "invalid lease" }
                val requestReceivedNs = System.nanoTime()
                val leaseExpiryNs = requestReceivedNs + (leaseMs * 1e6).toLong()
                val runExpiryNs = runMs?.let { requestReceivedNs + (it * 1e6).toLong() }
                val stdout = privateOutput(request.text("stdout"))
                val stderr = privateOutput(request.text("stderr"))
                val directory = File(request.text("directory"))
                var timeout = requestedTimeout
                var graceMs = requestedGraceMs
                var runLimited = false
                var launchAtNs = requestReceivedNs
                // Gate new launches until any in-progress reservation cleanup finishes and any prior cleanup failures recover,
                // charging any wait time against both the lease and run allowances.
                val launchWaitDeadline = minOf(leaseExpiryNs, runExpiryNs ?: Long.MAX_VALUE, requestReceivedNs + 10_000_000_000L)
                while (true) {
                    val cleanupsDone = awaitReservationCleanups(launchWaitDeadline)
                    if (runExpiryNs != null && System.nanoTime() >= runExpiryNs) {
                        cleaned = true
                        connection.send("{\"exitCode\": 124, \"runTimedOut\": true, \"signal\": 0, \"maxRssKiB\": null}\n")
                        channel.shutdownOutput()
                        try {
                            while (true) { if ((connection.receive(64, 5000) ?: break).isEmpty()) break }
                        } catch (_: java.io.IOException) {
                        }
                        return
                    }
                    if (System.nanoTime() >= leaseExpiryNs) throw java.util.concurrent.TimeoutException("lease expired")
                    if (!cleanupsDone) throw java.util.concurrent.TimeoutException("reservation cleanup still in progress")
                    if (pendingRecovery.isNotEmpty()) check(recoverPending()) { "supervisor fencing launches until prior cleanup recovers" }
                    var launched = false
                    var expiredBeforeLaunch = false
                    synchronized(launchLock) {
                        if (cleaningReservations > 0) return@synchronized
                        check(pendingRecovery.isEmpty()) { "supervisor fencing launches until prior cleanup recovers" }
                        if (nativeChannel != null) synchronized(ownerLock) {
                            require(experiment in owners) { "native reservation ended before launch" }
                        }
                        check(!stopping) { "service stopping" }
                        launchAtNs = System.nanoTime()
                        if (runExpiryNs != null && launchAtNs >= runExpiryNs) {
                            expiredBeforeLaunch = true
                            return@synchronized
                        }
                        if (launchAtNs >= leaseExpiryNs) throw java.util.concurrent.TimeoutException("lease expired")
                        if (runExpiryNs != null) {
                            val remainingRunMs = (runExpiryNs - launchAtNs) / 1_000_000.0
                            // Reserve shutdown and cleanup/transfer time inside the remaining active-time allowance.
                            graceMs = minOf(requestedGraceMs, Math.floor(remainingRunMs / 10))
                            val workMs = maxOf(0.0, remainingRunMs - graceMs - minOf(30000.0, Math.floor(remainingRunMs / 10)))
                            runLimited = workMs < requestedTimeout * 1000
                            timeout = minOf(requestedTimeout, workMs / 1000)
                        }
                        Files.writeString(Files.createFile(registry.resolve(marker), privateFile), marker)
                        experimentMarkers[marker] = experiment
                        val builder = ProcessBuilder(listOf(PERL, "-e", LAUNCHER, status.toString()) + argv.map { it!! })
                            .directory(directory).redirectInput(ProcessBuilder.Redirect.INHERIT)
                            .redirectOutput(ProcessBuilder.Redirect.to(stdout)).redirectError(ProcessBuilder.Redirect.to(stderr))
                        builder.environment().clear()
                        builder.environment().putAll(environment)
                        process = builder.start()
                        experimentPgids[marker] = process!!.pid()
                        launched = true
                    }
                    if (expiredBeforeLaunch) {
                        cleaned = true
                        connection.send("{\"exitCode\": 124, \"runTimedOut\": true, \"signal\": 0, \"maxRssKiB\": null}\n")
                        channel.shutdownOutput()
                        try {
                            while (true) { if ((connection.receive(64, 5000) ?: break).isEmpty()) break }
                        } catch (_: java.io.IOException) {
                        }
                        return
                    }
                    if (launched) break
                }
                val started = process!!
                val pgid = started.pid()
                val deadline = launchAtNs + (timeout * 1e9).toLong()
                var lease = leaseExpiryNs
                var code: Int? = null
                var runTimedOut = false
                while (started.isAlive) {
                    val current = System.nanoTime()
                    if (current >= lease) throw java.util.concurrent.TimeoutException("lease expired")
                    if (current >= deadline) {
                        cleanup(marker, minOf(graceMs.toLong(), maxOf(0L, (lease - current) / 1_000_000)), pgid = pgid)
                        code = 124
                        runTimedOut = runLimited
                        break
                    }
                    if (connection.readable(if (pending.isNotEmpty()) 0 else 100)) {
                        // Heartbeats are deliberately small, newline-delimited remaining monotonic lease durations.
                        val data = connection.read(64) ?: throw java.net.ConnectException("worker disconnected")
                        pending += data
                    }
                    while (pending.indexOf('\n'.code.toByte()) >= 0) {
                        val end = pending.indexOf('\n'.code.toByte())
                        val remaining = String(pending, 0, end).trim().toLong()
                        pending = pending.copyOfRange(end + 1, pending.size)
                        require(remaining > 0 && remaining <= 80000) { "invalid lease renewal" }
                        lease = System.nanoTime() + remaining * 1_000_000
                    }
                    require(pending.size <= 64) { "heartbeat too large" }
                }
                if (code == null) started.waitFor()
                cleanup(marker, pgid = pgid)
                cleaned = true
                if (!started.waitFor(10, TimeUnit.SECONDS)) throw java.util.concurrent.TimeoutException("process did not end")
                val ended = ended(started, status)
                connection.send("{\"exitCode\": ${code ?: ended.exitCode}, \"runTimedOut\": $runTimedOut, \"signal\": ${ended.signal}, \"maxRssKiB\": ${peak(status)}}\n")
                // Keep the read side open until the worker consumes the result. Closing with an unread
                // heartbeat can reset a Unix socket and hide an otherwise completed process's exit.
                channel.shutdownOutput()
                try {
                    while (true) { if ((connection.receive(64, 5000) ?: break).isEmpty()) break }
                } catch (_: java.io.IOException) {
                }
            } catch (error: Throwable) {
                System.err.println("supervisor request ended: ${error.javaClass.simpleName}")
                System.err.flush()
                // Do not log requests: they can contain paths and runtime credentials.
                if (process != null || registry.resolve(marker).exists()) {
                    val pgid = process?.pid()
                    try {
                        cleanup(marker, pgid = pgid)
                        cleaned = true
                    } catch (_: Throwable) {
                        // Retry once after a short pause; if cleanup still fails, fence new launches and retain the registry
                        // entry for active recovery rather than allowing new processes alongside surviving orphans.
                        try {
                            Thread.sleep(200)
                            cleanup(marker, pgid = pgid)
                            cleaned = true
                        } catch (retryError: Throwable) {
                            pendingRecovery[marker] = pgid ?: 0L
                            System.err.println("supervisor cleanup failed: ${retryError.javaClass.simpleName}")
                            System.err.flush()
                        }
                    }
                } else {
                    cleaned = true
                }
                runCatching { process?.waitFor(10, TimeUnit.SECONDS) }
                runCatching { connection.send("{\"error\":\"process supervision ended\"}\n") }
            } finally {
                if (cleaned) registry.resolve(marker).deleteIfExists()
                status.deleteIfExists()
                statuses.resolve("$marker.part").deleteIfExists()
                statuses.resolve("$marker$RSS_SUFFIX").deleteIfExists()
                statuses.resolve("$marker$RSS_SUFFIX.part").deleteIfExists()
                synchronized(launchLock) {
                    experimentMarkers.remove(marker)
                    experimentPgids.remove(marker)
                }
                connection.close()
            }
        }

        /** The launched command's end, from the launcher's status, or the launcher's own when it was killed. */
        private fun ended(launcher: Process, status: Path): Ended {
            val text = if (status.isRegularFile()) status.readText().trim() else null
            return when {
                text == null -> launcher.exitValue().let { if (it > 128) Ended(it, it - 128) else Ended(it, 0) }
                text.startsWith("exit ") -> Ended(text.removePrefix("exit ").toInt(), 0)
                text.startsWith("signal ") -> text.removePrefix("signal ").toInt().let { Ended(128 + it, it) }
                else -> throw java.io.IOException("cannot start the command: $text")
            }
        }

        /** The launched command's peak resident memory in KiB, as the launcher wrote it next to [status]; null when it did not. */
        private fun peak(status: Path): Long? =
            runCatching { status.resolveSibling(status.name + RSS_SUFFIX).readText().trim().toLong() }.getOrNull()?.takeIf { it > 0 }
    }

    private fun JsonObject.text(name: String): String =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("invalid $name")

    private fun JsonObject.number(name: String): Double {
        val value = this[name] as? JsonPrimitive ?: throw IllegalArgumentException("invalid $name")
        require(!value.isString) { "invalid $name" }
        return value.longOrNull?.toDouble() ?: value.doubleOrNull ?: throw IllegalArgumentException("invalid $name")
    }

    /** The output file, created private (0600) when new and truncated when not, as the earlier Python service opened it. */
    private fun privateOutput(path: String): File {
        val file = Path.of(path)
        if (!file.exists()) Files.createFile(file, privateFile)
        Files.newOutputStream(file).close()
        return file.toFile()
    }

    /** Run a short-lived inspection tool (such as `/bin/ps`) with stderr discarded and a hard stdout/wait deadline. */
    private fun runBoundedTool(vararg argv: String, timeoutSec: Long = 5): String {
        val proc = ProcessBuilder(*argv).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val output = ByteArrayOutputStream()
        val reader = Thread({
            try { proc.inputStream.copyTo(output) } catch (_: Exception) {}
        }, "supervisor-tool-read").apply { isDaemon = true; start() }
        try {
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor(1, TimeUnit.SECONDS)
                throw IllegalStateException("${argv[0]} timed out")
            }
            reader.join(1_000)
            check(proc.exitValue() == 0) { "${argv[0]} failed (${proc.exitValue()})" }
            return output.toString(Charsets.UTF_8)
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    /** The processes carrying [marker], by PID with their start identity. */
    fun owned(marker: String): Map<Long, String> {
        val result = HashMap<Long, String>()
        val needle = "$MARKER=$marker"
        if (mac) {
            // -E prints launch environment on Darwin; never print or persist this output.
            val text = runBoundedTool("/bin/ps", "-E", "-ww", "-A", "-o", "pid=,command=")
            for (line in text.lines()) {
                val parts = line.trim().split(Regex("\\s+"), limit = 2)
                if (parts.size == 2 && needle in parts[1].split(Regex("\\s+"))) {
                    val pid = parts[0].toLongOrNull() ?: continue
                    identity(pid)?.let { result[pid] = it }
                }
            }
        } else {
            val bytes = needle.toByteArray()
            Files.newDirectoryStream(Path.of("/proc")) { it.name.all(Char::isDigit) }.use { entries ->
                for (entry in entries) {
                    val environ = try { entry.resolve("environ").readBytes() } catch (_: Exception) { continue }
                    if (entries(environ).any { it.contentEquals(bytes) }) {
                        val pid = entry.name.toLong()
                        identity(pid)?.let { result[pid] = it }
                    }
                }
            }
        }
        return result
    }

    /** Processes belonging to launcher session/process group [pgid], catching children that scrub [MARKER] (e.g. `env -i`). */
    fun groupMembers(pgid: Long): Map<Long, String> {
        if (pgid <= 1) return emptyMap()
        val self = ProcessHandle.current().pid()
        val result = HashMap<Long, String>()
        if (mac) {
            val text = runBoundedTool("/bin/ps", "-A", "-o", "pid=,pgid=")
            for (line in text.lines()) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size == 2) {
                    val pid = parts[0].toLongOrNull() ?: continue
                    val memberPgid = parts[1].toLongOrNull() ?: continue
                    if (memberPgid == pgid && pid != self) {
                        identity(pid)?.let { result[pid] = it }
                    }
                }
            }
        } else {
            Files.newDirectoryStream(Path.of("/proc")) { it.name.all(Char::isDigit) }.use { entries ->
                for (entry in entries) {
                    val pid = entry.name.toLongOrNull() ?: continue
                    if (pid == self) continue
                    val stat = try { entry.resolve("stat").readText() } catch (_: Exception) { continue }
                    val afterComm = stat.substringAfterLast(")", "")
                    if (afterComm.isEmpty()) continue
                    val fields = afterComm.trim().split(" ")
                    if (fields.size > 19) {
                        val memberPgid = fields[2].toLongOrNull()
                        val memberSid = fields[3].toLongOrNull()
                        if (memberPgid == pgid || memberSid == pgid) {
                            result[pid] = fields[19]
                        }
                    }
                }
            }
        }
        return result
    }

    private fun entries(environ: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var start = 0
        for (i in environ.indices) if (environ[i] == 0.toByte()) { result += environ.copyOfRange(start, i); start = i + 1 }
        if (start < environ.size) result += environ.copyOfRange(start, environ.size)
        return result
    }

    /** The process's start time, which a reused PID does not share; null once it is gone. */
    fun identity(pid: Long): String? = try {
        if (mac) ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { it.toString() }.orElse(null)
        else Path.of("/proc/$pid/stat").readText().substringAfterLast(")").trim().split(" ")[19]
    } catch (_: Exception) {
        null
    }

    private fun signal(processes: Map<Long, String>, name: String) {
        val current = processes.filter { (pid, start) -> identity(pid) == start }.keys
        if (current.isEmpty()) return
        when (name) {
            "TERM" -> current.forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroy() } }
            "KILL" -> current.forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
            // Java sends only TERM and KILL itself.
            else -> ProcessBuilder(listOf("/bin/sh", "-c", "kill -$name \"$@\" 2>/dev/null", "sh") + current.map { it.toString() })
                .redirectErrorStream(true).start().apply { inputStream.readAllBytes(); waitFor() }
        }
    }

    /** End every process carrying [marker] or still in launcher session/group [pgid]: TERM and up to [graceMs] to leave, then freeze and kill them. */
    fun cleanup(marker: String, graceMs: Long = 0, pgid: Long? = null) {
        val self = ProcessHandle.current().pid()
        fun targets(): Map<Long, String> {
            val matched = HashMap<Long, String>(owned(marker))
            if (pgid != null) matched.putAll(groupMembers(pgid))
            matched.remove(self)
            return matched
        }
        if (graceMs > 0) {
            signal(targets(), "TERM")
            val until = System.nanoTime() + graceMs * 1_000_000
            while (System.nanoTime() < until && targets().isNotEmpty()) Thread.sleep(50)
        }
        // Freeze before killing so a surviving parent cannot fork between scans.
        val found = HashMap<Long, String>()
        for (attempt in 1..20) {
            val current = targets()
            signal(current, "STOP")
            val fresh = current.keys - found.keys
            found.putAll(current)
            if (fresh.isEmpty()) break
        }
        signal(found, "KILL")
    }

    private fun ByteArray.indexOf(value: Byte): Int { for (i in indices) if (this[i] == value) return i; return -1 }
}
