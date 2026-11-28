package com.eignex.lab.store

import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.util.*

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Private mutable worktrees keep the shared verified distribution immutable. Prefer filesystem clones where supported. */
internal object WorkerTrees {
    fun copySelected(source: Path, destination: Path, paths: List<String>, checkActive: () -> Unit) {
        checkActive(); require(!Files.exists(destination)); Files.createDirectories(destination)
        val selected = mutableListOf<Path>()
        for (name in paths.distinct().map(::safeRelative).sortedBy { it.nameCount }) {
            if (selected.none { name.startsWith(it) }) selected.add(name)
        }
        val canonical = source.toRealPath()
        for (relative in selected) {
            checkActive()
            val file = source.resolve(relative)
            require(file.toRealPath().startsWith(canonical) && !Files.isSymbolicLink(file)) { "workspace input escapes source" }
            val target = destination.resolve(relative)
            Files.createDirectories(target.parent)
            copyEntries(listOf(file), target.parent, checkActive)
        }
    }

    private fun copyEntries(entries: List<Path>, destination: Path, checkActive: () -> Unit) {
        val mac = System.getProperty("os.name").lowercase().contains("mac")
        for (batch in entries.chunked(64)) {
            checkActive()
            val clone = mac && Files.getFileStore(batch.first()) == Files.getFileStore(destination)
            val remaining = if (clone) batch.filterNot { MacClones.copy(it, destination.resolve(it.fileName), checkActive) } else batch
            if (remaining.isEmpty()) continue
            val command = (if (mac) listOf("/bin/cp", if (clone) "-cR" else "-Rp")
                else listOf("/bin/cp", "--reflink=auto", "-Rp")) + remaining.map(Path::toString) + destination.toString()
            val started = System.nanoTime()
            val process = ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            withOwnedCopyProcess(process) {
                while (!process.waitFor(20, TimeUnit.MILLISECONDS)) checkActive()
                if (process.exitValue() != 0) throw java.io.IOException("private tree copy failed")
                val elapsed = (System.nanoTime()-started)/1_000_000
                if (elapsed > 250) println("worker tree copy timing: group=${destination.fileName} entries=${batch.size} clone=$clone elapsedMs=$elapsed")
            }
        }
    }

    fun copy(source: Path, destination: Path, checkActive: () -> Unit) = copyPrivateTree(source, destination, checkActive)
}
