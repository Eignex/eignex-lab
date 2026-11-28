package com.eignex.lab.cli

import com.eignex.lab.capacity.*
import com.eignex.lab.domain.*
import com.eignex.lab.nomad.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class NomadCoordinatorSettings(
    val address: String, val tokenFile: String, val keyStore: String, val trustStore: String, val passwordFile: String,
    val workerPort: Int = 8091, val bindAddress: String = "127.0.0.1", val namespace: String = "default",
    val privateNetwork: Boolean = false,
    val capacity: CapacityIntegration? = null,
    val privateBindAddress: String? = null,
) {
    init {
        require(workerPort in 1..65535)
        require(privateNetwork || bindAddress in setOf("127.0.0.1", "localhost", "::1")) { "non-loopback worker listener requires an authenticated private transport" }
        require(privateBindAddress == null || privateNetwork && privateBindAddress != bindAddress) { "additional listener requires a distinct authenticated private interface" }
        require(URI.create(address).scheme == "https") { "coordinator requires Nomad mTLS" }
    }

    /** The Nomad API over mutual TLS, with this coordinator's token, in its namespace. */
    fun client(): NomadClient = NomadClient(URI.create(address), Path.of(tokenFile),
        NomadClient.tlsClient(Path.of(keyStore), Path.of(trustStore), Path.of(passwordFile)), namespace)
}

/** Reconciles the lab's Nomad sessions and capacity: a [NomadCoordinator] from its settings file and the environment. */
object NomadCoordinatorCli {
    fun main(args: List<String>): Int = runCatching {
        require(args.size == 1) { "usage: nomad-coordinator SETTINGS.json" }
        val settings = Json.decodeFromString<NomadCoordinatorSettings>(Files.readString(Path.of(args.single())))
        val config = Config.fromEnv(cpu = NodeTags.probeLocal())
        NomadCoordinator(settings, config, NomadCoordinatorSettings::client).serve(wait = true)
        0
    }.getOrElse { System.err.println("nomad-coordinator: ${it.message}"); 2 }
}
