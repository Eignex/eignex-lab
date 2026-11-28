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

    /** Check that the coordinator admits jobs against the same capacity file the API uses, when both specify one. */
    internal fun clusterSettings(config: Config): ClusterSettings {
        val queue = requireNotNull(config.nomadQueue) { "Nomad requires LAB_NOMAD_QUEUE_SETTINGS" }
        val capacityFile = capacity?.let { Path.of(it.settingsFile) }
        require(config.nomadCapacitySettings == null || capacityFile == null || config.nomadCapacitySettings == capacityFile) {
            "LAB_NOMAD_CAPACITY_SETTINGS (${config.nomadCapacitySettings}) is not the coordinator's capacity settings file ($capacityFile)"
        }
        if (capacityFile == config.nomadCapacitySettings) return checkNotNull(config.cluster)
        return ClusterSettings(queue, capacityFile?.let(CapacitySettings::read))
    }
}

/** Reconciles the lab's Nomad sessions and capacity: a [NomadCoordinator] from its settings file and the environment. */
object NomadCoordinatorCli {
    fun main(args: List<String>): Int = runCatching {
        val checkConfig = args.size == 2 && args[1] == "--check-config"
        require(args.size == 1 || checkConfig) { "usage: nomad-coordinator SETTINGS.json [--check-config]" }
        val file = Path.of(args[0])
        val settings = runCatching { Json.decodeFromString<NomadCoordinatorSettings>(Files.readString(file)) }.getOrElse {
            throw IllegalArgumentException("$file does not parse: ${it.message?.lineSequence()?.first()}", it)
        }
        val config = Config.fromEnv(cpu = NodeTags.probeLocal())
        if (checkConfig) settings.clusterSettings(config)
        else NomadCoordinator(settings, config, NomadCoordinatorSettings::client).serve(wait = true)
        0
    }.getOrElse { System.err.println("nomad-coordinator: ${it.message}"); 2 }
}
