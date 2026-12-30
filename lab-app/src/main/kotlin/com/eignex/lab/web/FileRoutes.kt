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

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.withCharset
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.io.File
import java.io.RandomAccessFile

/**
 * A job's files, listed and read. They live on the job files' volume ([Config.jobsDir]): while it is not mounted, or
 * does not answer, they are unavailable, which is said as such rather than as missing files.
 */
internal fun Route.fileRoutes(services: ApiServices) {
    val config = services.config
    val store = services.store
    get("/jobs/{id}/files") {
        val id = io { call.existingJobId(store) }
        val waitSec = call.request.queryParameters["waitSec"]?.let {
            it.toLongOrNull()?.takeIf { seconds -> seconds in 1..30 } ?: throw ApiError.Invalid("waitSec must be 1 to 30 seconds")
        }
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val snapshot = if (waitSec == null) io { services.fileInventory.get(id) }
            else services.fileInventory.await(id, waitSec * 1_000)
        if (snapshot == null) {
            call.response.header(HttpHeaders.RetryAfter, "2")
            val detail = services.fileInventory.readiness(id).detail()
            services.fileInventory.failure(id)?.let {
                if (it is ApiError.Unavailable) throw ApiError.Unavailable(it.message ?: "file inventory unavailable", detail)
                throw it
            }
            throw ApiError.Unavailable("complete file inventory is being prepared or temporarily unavailable; retry shortly", detail)
        }
        call.response.header("X-Lab-Inventory-Age-Ms", services.fileInventory.age(snapshot).toString())
        if (call.wantsHtml()) call.respondHtml(filesPage(id, snapshot.files))
        else call.respondText(snapshot.json, ContentType.Application.Json)
    }
    get("/jobs/{id}/files/{path...}") {
        val id = io { call.existingJobId(store) }
        requireJobFiles(config.paths)
        val tail = call.parameters["tail"]?.let {
            it.toLongOrNull()?.takeIf { bytes -> bytes in 0..MAX_TAIL_BYTES } ?: throw ApiError.Invalid("tail must be 0 to $MAX_TAIL_BYTES bytes")
        }
        val segments = call.parameters.getAll("path").orEmpty()
        val archive = io { services.preparedArchives.resolve(id, segments) }
        val accepted = if (archive == null) io { services.acceptedFiles.resolve(id, segments) } else null
        val blob = archive?.blob ?: accepted?.blob
        val diskFile = if (blob == null) io { (jobFile(config.jobDir(id), segments) ?: WorkerLogs.resolve(store, config.jobDir(id), id, segments))?.toFile() }
            ?: throw ApiError.NotFound("no such file") else null
        if (tail == null) (archive?.sha256 ?: accepted?.sha256)?.let { call.response.header(HttpHeaders.ETag, "\"$it\"") }
        val extension = segments.last().substringAfterLast('.', "")
        val contentType = when {
            archive != null -> ContentType("application", "zip")
            // Logs and command output open in the browser instead of downloading.
            extension in TEXT_FILES -> ContentType.Text.Plain.withCharset(Charsets.UTF_8)
            accepted != null -> java.net.URLConnection.getFileNameMap().getContentTypeFor(segments.last())
                ?.let { ContentType.parse(it) } ?: ContentType.Application.OctetStream
            else -> null
        }
        when {
            tail != null -> call.respondText(io { blob?.readTail(tail) ?: tail(diskFile!!, tail) }, ContentType.Text.Plain)
            blob is ArtifactBlob.Loose -> call.respond(LocalFileContent(blob.file.toFile(), contentType!!))
            blob != null -> call.respondOutputStream(contentType!!) {
                io { blob.open().use { input -> input.copyTo(this) } }
            }
            contentType != null -> call.respond(LocalFileContent(diskFile!!, contentType))
            else -> call.respondFile(diskFile!!)
        }
    }
}

/**
 * Fail, as [ApiError.Unavailable] with why, while the job files cannot be used ([Volumes.jobFiles]): their volume is
 * missing, or does not answer within the probe's timeout ([VolumeAccess]). That is said at once while a probe is known
 * to be stuck, rather than leave a request thread blocked on the volume.
 */
private suspend fun requireJobFiles(paths: DataPaths) {
    io { Volumes.jobFiles(paths) }?.let { throw ApiError.Unavailable("job files unavailable: $it") }
}

/**
 * The last [bytes] of a file that may still be growing, or be truncated while it is read: then what is left of the tail.
 * [length] reads the file's length, once, so a file that grows meanwhile gives no more than [bytes].
 */
internal fun tail(file: File, bytes: Long, length: (RandomAccessFile) -> Long = RandomAccessFile::length): String =
    RandomAccessFile(file, "r").use { raf ->
        val end = length(raf)
        val start = maxOf(0, end - bytes)
        raf.seek(start)
        val buffer = ByteArray((end - start).toInt())
        var read = 0
        while (read < buffer.size) {
            val count = raf.read(buffer, read, buffer.size - read)
            if (count < 0) break
            read += count
        }
        String(buffer, 0, read)
    }

private val TEXT_FILES = setOf("", "out", "err", "log", "txt", "sha", "pid")

/** The most a `?tail=` read returns, so one request cannot pull a whole large file into memory. */
private const val MAX_TAIL_BYTES = 16L * 1024 * 1024
