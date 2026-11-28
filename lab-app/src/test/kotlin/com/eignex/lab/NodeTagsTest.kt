package com.eignex.lab

import com.eignex.lab.util.*
import com.eignex.lab.domain.*
import com.eignex.lab.store.*
import com.eignex.lab.analysis.*
import com.eignex.lab.capacity.*
import com.eignex.lab.execution.*
import com.eignex.lab.worker.*
import com.eignex.lab.nomad.*
import com.eignex.lab.web.*
import com.eignex.lab.cli.*

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NodeTagsTest {
    @Test
    fun `hardware profile shows one SIMD tier without changing compatibility tags`() {
        val profiles = mapOf(
            setOf("arch:x86_64", "simd:avx2") to "x86_64 / AVX2",
            setOf("arch:x86_64", "simd:avx2", "simd:avx512f", "simd:avx512") to "x86_64 / AVX-512",
            setOf("arch:arm64", "simd:neon") to "ARM64 / NEON",
            setOf("arch:arm64", "simd:neon", "simd:sve") to "ARM64 / SVE",
            setOf("arch:arm64", "simd:neon", "simd:sve", "simd:sve2") to "ARM64 / SVE2",
            setOf("arch:arm64", "simd:neon", "simd:sme", "simd:sme2") to "ARM64 / SME2",
        )
        for ((tags, expected) in profiles) assertEquals(expected, NodeTags.hardwareProfile(tags))
        assertTrue(NodeTags.matches(NodeSelector(require = setOf("simd:avx2")), profiles.keys.elementAt(1)))
    }
    private val x86 = CpuCapabilities("x86_64", setOf("avx2", "avx512f"), "test x86", true)
    private val arm = CpuCapabilities("arm64", setOf("neon", "sme", "sme2"), "test arm", true)

    @Test
    fun `ordinary jobs omit selectors and accept the existing host policy`() {
        val spec = ExperimentSpec("ordinary", problems = listOf(mapOf("suite" to "s")))
        assertFalse("nodeTags" in Json.encodeToString(ExperimentSpec.serializer(), spec))
        assertTrue(NodeTags.matches(null, emptySet()))
        assertEquals(Experiments.fingerprint(spec), Experiments.fingerprint(spec.copy(nodeTags = NodeSelector())))
        assertTrue(NodeTags.onDemand(profile = true, null))
        assertFalse(NodeTags.onDemand(profile = false, null))
    }

    @Test
    fun `required and excluded tags match capabilities and arbitrary operator labels`() {
        val tags = NodeTags.observed(x86, setOf("fast-ssd"), cloud = true, spot = true)
        assertTrue(NodeTags.matches(NodeSelector(require = setOf("fast-ssd", "simd:avx512", "spot")), tags))
        assertFalse(NodeTags.matches(NodeSelector(require = setOf("simd:avx2"), exclude = setOf("simd:avx512")), tags))
        assertFalse(NodeTags.matches(NodeSelector(exclude = setOf("spot")), tags))
        assertFailsWith<IllegalArgumentException> { NodeTags.validate(NodeSelector(setOf("spot"), setOf("spot"))) }
        assertFailsWith<IllegalArgumentException> { NodeTags.validate(NodeSelector(setOf("arch:arm64", "arch:x86_64"))) }
    }

    @Test
    fun `operator labels cannot fabricate CPU features or market facts`() {
        val tags = NodeTags.observed(arm, setOf("simd:avx512", "spot", "arch:x86_64", "cpu:graviton3", "dedicated-bench"))
        assertTrue(NodeTags.matches(NodeSelector(require = setOf("dedicated-bench", "simd:sme2")), tags))
        assertFalse("spot" in tags || "arch:x86_64" in tags || "simd:avx512" in tags || "cpu:graviton3" in tags)
        assertFalse("simd:sve" in tags)
        assertFalse(NodeTags.matches(NodeSelector(exclude = setOf("simd:avx512")), CpuCapabilities().tags))
    }

    @Test
    fun `the detected CPU family is a cpu tag beside the architecture and SIMD tags`() {
        val m4 = arm.copy(model = "Apple M4 Pro", family = "apple-m4")
        val tags = NodeTags.observed(m4, setOf("apple-m4", "cpu:apple-m1"))
        assertEquals(setOf("arch:arm64", "simd:neon", "simd:sme", "simd:sme2", "cpu:apple-m4", "apple-m4", "local"), tags)
        assertTrue(NodeTags.matches(NodeSelector(require = setOf("cpu:apple-m4", "simd:sme2")), tags))
        assertFalse(NodeTags.matches(NodeSelector(require = setOf("cpu:apple-m1")), tags))
        assertEquals("apple-m4", NodeTags.family(tags))
        // A hand-set bare label stays an ordinary operator label.
        assertTrue(NodeTags.matches(NodeSelector(require = setOf("apple-m4")), tags))
        // An unknown CPU, an older probe's output and an undetected machine have no family; the other tags are unchanged.
        assertEquals(arm.tags, arm.copy(family = null).tags)
        assertNull(NodeTags.family(arm.tags))
        assertFalse(NodeTags.matches(NodeSelector(require = setOf("cpu:apple-m4")), arm.tags))
        val undetected = CpuCapabilities(family = "apple-m4")
        assertEquals(setOf("arch:unknown", "hardware:unknown"), undetected.tags)
        assertFalse(NodeTags.matches(NodeSelector(exclude = setOf("cpu:apple-m4")), undetected.tags))
        assertFailsWith<IllegalArgumentException> { NodeTags.validate(NodeSelector(setOf("cpu:icelake", "cpu:sapphirerapids"))) }
    }

    @Test
    fun `parsing keeps a well-formed family and tolerates an older probe without one`() {
        val old = NodeTags.parse("arch=aarch64\nmodel=\nfeatures=asimd sve\ndetected=1\n")
        assertNull(old.family)
        assertEquals(setOf("arch:arm64", "simd:asimd", "simd:neon", "simd:sve"), old.tags)
        assertEquals("graviton3", NodeTags.parse("arch=aarch64\nfeatures=asimd sve\nfamily=graviton3\ndetected=1\n").family)
        assertNull(NodeTags.parse("arch=aarch64\nfeatures=asimd\nfamily=\ndetected=1\n").family)
        assertNull(NodeTags.parse("arch=aarch64\nfeatures=asimd\nfamily=Graviton 3\ndetected=1\n").family)
    }

    @Test
    fun `Linux probing names the family from the CPU identity every core reports`() {
        val graviton = "BogoMIPS\t: 243.75\nFeatures\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp ssbs\n" +
            "CPU implementer\t: 0x41\nCPU architecture: 8\nCPU variant\t: 0x3\nCPU part\t: 0xd0c\nCPU revision\t: 1\n"
        fun intel(model: Int, name: String) = "vendor_id\t: GenuineIntel\ncpu family\t: 6\nmodel\t\t: $model\nmodel name\t: $name\n" +
            "stepping\t: 6\nflags\t\t: fpu vme sse2 avx avx2 avx512f\n"
        val zen2 = "vendor_id\t: AuthenticAMD\ncpu family\t: 23\nmodel\t\t: 49\nmodel name\t: AMD EPYC 7R32\nstepping\t: 0\nflags\t\t: fpu sse2 avx avx2\n"
        val families = mapOf(
            cpus(graviton) to "graviton2",
            cpus(graviton.replace("0x3", "0x1").replace("0xd0c", "0xd40")) to "graviton3",
            cpus(graviton.replace("0x3", "0x0").replace("0xd0c", "0xd4f")) to "graviton4",
            cpus(intel(106, "Intel(R) Xeon(R) Platinum 8375C CPU @ 2.90GHz")) to "icelake",
            cpus(intel(143, "Intel(R) Xeon(R) Platinum 8488C")) to "sapphirerapids",
            cpus(zen2) to "zen2",
            cpus(zen2.replace("cpu family\t: 23\nmodel\t\t: 49", "cpu family\t: 25\nmodel\t\t: 1").replace("7R32", "7R13 Processor")) to "zen3",
            // Cascade Lake, a client CPU and an Arm core it does not know: no family.
            cpus(intel(85, "Intel(R) Xeon(R) Platinum 8259CL CPU @ 2.50GHz")) to null,
            cpus(intel(154, "12th Gen Intel(R) Core(TM) i9-12900H")) to null,
            cpus(graviton.replace("0xd0c", "0xd0b")) to null,
            // Cores that disagree have no one family.
            cpus(graviton) + cpus(graviton.replace("0xd0c", "0xd40"), from = 2) to null,
        )
        for ((cpuinfo, family) in families) {
            val machine = if ("CPU part" in cpuinfo) "aarch64" else "x86_64"
            val probed = probe("Linux", machine, cpuinfo = cpuinfo)
            assertEquals(family, probed.family, cpuinfo.lineSequence().first { "CPU part" in it || "model name" in it })
            assertTrue(probed.detected)
            assertEquals(family?.let { "cpu:$it" }, probed.tags.singleOrNull { it.startsWith("cpu:") })
        }
        assertEquals("Intel(R) Xeon(R) Platinum 8488C", probe("Linux", "x86_64", cpuinfo = cpus(intel(143, "Intel(R) Xeon(R) Platinum 8488C"))).model)
    }

    @Test
    fun `macOS probing names Apple M-series families from the brand string`() {
        val families = mapOf("Apple M1" to "apple-m1", "Apple M2 Max" to "apple-m2", "Apple M3 Ultra" to "apple-m3",
            "Apple M4 Pro" to "apple-m4", "Apple M4" to "apple-m4", "Intel(R) Core(TM) i9-9980HK CPU @ 2.40GHz" to null)
        for ((brand, family) in families) {
            val probed = probe("Darwin", "arm64", sysctl = mapOf("machdep.cpu.brand_string" to brand, "hw.optional.neon" to "1"))
            assertEquals(family, probed.family, brand)
            assertEquals(brand, probed.model)
        }
    }

    @Test
    fun `native targets take the local machine's detected family and refuse a contradicting declaration`() {
        val root = Files.createTempDirectory("native family")
        val m4 = arm.copy(family = "apple-m4")
        val settings = Config(dataDir = root, cpuCapabilities = m4, nomadQueueSettings = cloudQueue(root)).nomadQueue!!
        assertEquals(setOf("arch:arm64", "simd:neon", "cpu:apple-m4"), settings.targets.single { it.native }.tags)
        assertNull(NodeTags.family(settings.targets.single { !it.native }.tags))
        // Undetected, or a CPU without a known family: the declarations stand.
        val declared = Config(dataDir = root, cpuCapabilities = arm, nomadQueueSettings = cloudQueue(root)).nomadQueue!!
        assertEquals(setOf("arch:arm64", "simd:neon"), declared.targets.single { it.native }.tags)
        assertEquals(declared, declared.withLocalCpu(CpuCapabilities(family = "apple-m4")))
        // A matching declaration is kept; another family is a settings error.
        val pinned = writeExampleQueue(root.resolve("pinned.json")) { it.replaceFirst("\"simd:neon\"]", "\"simd:neon\", \"cpu:apple-m4\"]") }
        assertEquals(settings.targets.single { it.native },
            Config(dataDir = root, cpuCapabilities = m4, nomadQueueSettings = pinned).nomadQueue!!.targets.single { it.native })
        val wrong = writeExampleQueue(root.resolve("wrong.json")) { it.replaceFirst("\"simd:neon\"]", "\"simd:neon\", \"cpu:apple-m1\"]") }
        val refused = assertFailsWith<IllegalArgumentException> { Config(dataDir = root, cpuCapabilities = m4, nomadQueueSettings = wrong).nomadQueue }
        assertContains(refused.message.orEmpty(), "declares cpu:apple-m1, but this machine's CPU is cpu:apple-m4")
    }

    @Test
    fun `a cpu tag places a job only on targets declaring that family`() {
        val root = Files.createTempDirectory("family placement")
        val queue = writeExampleQueue(root.resolve("queue.json")) { it.replace("\"simd:avx2\"]", "\"simd:avx2\", \"cpu:zen2\"]") }
        val config = Config(dataDir = root, cpuCapabilities = arm.copy(family = "apple-m4"), nomadQueueSettings = queue)
        val spec = ExperimentSpec("profile", profile = ProfileMain(script = "run.sh"), nodeTags = NodeSelector(require = setOf("cpu:zen2")))
        assertEquals(Experiments.AWS_HOST, Placement.host(spec, spec.name, config.workers))
        assertEquals(listOf("linux-amd64-spot"), config.nomadQueue!!.matching(spec, spec.name).map { it.template.nodeClass })
        val graviton = spec.copy(nodeTags = NodeSelector(require = setOf("cpu:graviton3")))
        assertTrue(config.nomadQueue!!.matching(graviton, graviton.name).isEmpty())
        assertFailsWith<IllegalArgumentException> { Placement.host(graviton, graviton.name, config.workers) }
        // The local machine's family matches it, so a job that stays local may require it.
        val local = spec.copy(nodeTags = NodeSelector(require = setOf("cpu:apple-m4")))
        assertEquals(listOf("lab-native"), config.nomadQueue!!.matching(local, local.name).map { it.template.nodeClass })
        assertTrue(Placement.localEligible(local, config.localNodeTags))
    }

    /** [block] as the /proc/cpuinfo entries of two CPUs numbered from [from]. */
    private fun cpus(block: String, from: Int = 0) = (from until from + 2).joinToString("") { "processor\t: $it\n$block\n" }

    /** node-capabilities.sh on a stub host: uname says [system] and [machine], [cpuinfo] is /proc/cpuinfo and sysctl answers [sysctl]. */
    private fun probe(system: String, machine: String, cpuinfo: String = "", sysctl: Map<String, String> = emptyMap()): CpuCapabilities {
        val root = Files.createTempDirectory("probe")
        try {
            val bin = Files.createDirectories(root.resolve("bin"))
            Files.createDirectories(root.resolve("proc")).resolve("cpuinfo").writeText(cpuinfo)
            bin.resolve("uname").apply { writeText("#!/bin/sh\nif [ \"\$1\" = -m ]; then echo $machine; else echo $system; fi\n"); toFile().setExecutable(true) }
            val answers = sysctl.entries.joinToString("") { (key, value) -> "$key) printf '%s\\n' '$value' ;;\n" }
            bin.resolve("sysctl").apply { writeText("#!/bin/sh\ncase \"\$2\" in\n$answers*) exit 1 ;;\nesac\n"); toFile().setExecutable(true) }
            val process = ProcessBuilder("bash", "-c", NodeTags.probeScript).apply {
                environment()["PATH"] = "$bin:${System.getenv("PATH")}"
                environment()["LAB_HOST_ROOT"] = root.toString()
            }.start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), process.errorStream.bufferedReader().readText())
            return NodeTags.parse(output)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test
    fun `tag order does not change experiment identity`() {
        val spec = ExperimentSpec("p", profile = ProfileMain(script = "run.sh"), nodeTags = NodeSelector(linkedSetOf("a", "b")))
        assertEquals(Experiments.fingerprint(spec), Experiments.fingerprint(spec.copy(nodeTags = NodeSelector(linkedSetOf("b", "a")))))
    }

    @Test
    fun `placement chooses cloud only when the local node does not match and refuses unsatisfied selectors`() {
        val root = Files.createTempDirectory("tag placement")
        val config = Config(dataDir = root, cpuCapabilities = arm, nomadQueueSettings = cloudQueue(root))
        val spec = ExperimentSpec("profile", profile = ProfileMain(script = "run.sh"), nodeTags = NodeSelector(require = setOf("simd:avx512")))

        assertEquals(Experiments.AWS_HOST, Placement.host(spec, spec.name, config.workers))
        assertFailsWith<IllegalArgumentException> { Placement.host(spec.copy(nodeTags = NodeSelector(require = setOf("missing-host"))), spec.name, config.workers) }
        assertFailsWith<IllegalArgumentException> { Placement.host(spec.copy(nodeTags = NodeSelector(require = setOf("simd:sme"))), spec.name, config.workers) }
    }

    @Test
    fun `submission allows cloud only core capacity and refuses unavailable tags`() = testApplication {
        val root = Files.createTempDirectory("tag api")
        val config = Config(dataDir = root, cpuCapabilities = arm, cores = 2, maxParallel = 2, auth = Auth.Disabled, nomadQueueSettings = cloudQueue(root))
        val store = Store(config.database)
        application { api(config, store, HostReport("test", 2, "java")) }
        suspend fun submit(tag: String) = client.post("/experiments") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"cloud","description":"hardware run","bench":{"manifest":"bench.json"},"base":{"ref":"0123456789abcdef","param.cpus":"4"},"tags":["$tag"]}""")
        }
        assertEquals(HttpStatusCode.Created, submit("simd:avx512").status)
        val job = store.active().single()
        assertEquals(Experiments.AWS_HOST, job.experiment!!.host)
        assertEquals("4", job.experiment!!.base["param.cpus"])
        assertEquals(HttpStatusCode.BadRequest, submit("missing-node").status)
        assertEquals(1, store.active().size)
    }

    private fun cloudQueue(root: java.nio.file.Path): java.nio.file.Path = writeExampleQueue(root.resolve("queue.json")) { it.replace("simd:avx2", "simd:avx512") }

    @Test
    fun `macOS probing detects SME independently from ordinary SVE`() {
        val root = Files.createTempDirectory("mac probe")
        try {
            root.resolve("uname").apply { writeText("#!/bin/sh\nif [ \"\$1\" = -m ]; then echo arm64; else echo Darwin; fi\n"); toFile().setExecutable(true) }
            root.resolve("sysctl").apply {
                writeText("#!/bin/sh\ncase \"\$2\" in hw.optional.neon|hw.optional.arm.FEAT_SME|hw.optional.arm.FEAT_SME2) echo 1;; *) exit 1;; esac\n")
                toFile().setExecutable(true)
            }
            val process = ProcessBuilder("bash", "-c", NodeTags.probeScript).apply { environment()["PATH"] = "$root:${System.getenv("PATH")}" }.start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor())
            val tags = NodeTags.parse(output).tags
            assertTrue("simd:sme" in tags && "simd:sme2" in tags && "simd:neon" in tags)
            assertFalse("simd:sve" in tags || "hardware:unknown" in tags)
        } finally { root.toFile().deleteRecursively() }
    }
}
