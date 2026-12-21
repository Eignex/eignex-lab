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

import org.gradle.testkit.runner.GradleRunner
import java.nio.file.Files
import kotlin.test.*

class WorkerBuildPolicyTest {
    @Test fun `explicit native CLI builds retain executable configuration while JVM builds omit it`() {
        val root = testDir("worker-native-build-policy")
        try {
            Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'fixture'")
            val plugin = root.resolve("buildSrc/src/main/groovy/com.eignex.cli.gradle")
            Files.createDirectories(plugin.parent)
            Files.writeString(root.resolve("buildSrc/build.gradle"), "plugins { id 'groovy-gradle-plugin' }")
            Files.writeString(plugin, """
                import org.gradle.api.provider.Property
                abstract class CliExtension { abstract Property<Boolean> getReleaseAssetsEnabled() }
                def cli = extensions.create('eignexCli', CliExtension)
                cli.releaseAssetsEnabled.convention(true)
                afterEvaluate {
                    if (cli.releaseAssetsEnabled.get()) {
                        tasks.register('linkReleaseExecutableLinuxX64') {
                            dependsOn 'test'
                            doLast { println('native executable prepared') }
                        }
                    }
                }
            """.trimIndent())
            Files.writeString(root.resolve("build.gradle"), """
                plugins { id 'java'; id 'com.eignex.cli' }
                tasks.register('installDist') {
                    doLast { assert tasks.findByName('linkReleaseExecutableLinuxX64') == null }
                }
            """.trimIndent())
            val invalid = root.resolve("src/test/java/Invalid.java")
            Files.createDirectories(invalid.parent)
            Files.writeString(invalid, "Test sources must not even be compiled")
            val init = root.resolve("worker.init.gradle")
            Files.writeString(init, requireNotNull(javaClass.getResource("/worker-jvm.init.gradle")).readText())
            fun build(task: String) = GradleRunner.create().withProjectDir(root.toFile()).withArguments(
                task, "--init-script", init.toString(), "--offline",
            ).build()
            assertNotNull(build("installDist").task(":installDist"))
            val native = build(":linkReleaseExecutableLinuxX64")
            assertContains(native.output, "native executable prepared")
            assertTrue(native.tasks.none { it.path.contains("test", ignoreCase = true) }, native.tasks.toString())
        } finally { deleteTree(root) }
    }

    @Test fun `runtime builds omit standard and custom tests and their compilation dependencies`() {
        val root = testDir("worker-build-policy")
        try {
            Files.createDirectory(root.resolve("subproject"))
            Files.writeString(root.resolve("settings.gradle"), "rootProject.name = 'fixture'; include 'subproject'")
            Files.writeString(root.resolve("build.gradle"), """
                allprojects {
                    apply plugin: 'java'
                    tasks.register('testFixture') { doLast { throw new GradleException('unnecessary fixture') } }
                    tasks.register('integrationTest', Test) { dependsOn 'testClasses', 'testFixture' }
                    tasks.register('installDist') {
                        dependsOn 'jar', 'test', 'integrationTest'
                        doLast { println('runtime artifacts prepared') }
                    }
                }
            """.trimIndent())
            for (project in listOf(root, root.resolve("subproject"))) {
                val source = project.resolve("src/test/java/Invalid.java")
                Files.createDirectories(source.parent)
                Files.writeString(source, "Test sources must not even be compiled")
            }
            val init = root.resolve("worker.init.gradle")
            Files.writeString(init, requireNotNull(javaClass.getResource("/worker-jvm.init.gradle")).readText())
            val result = GradleRunner.create().withProjectDir(root.toFile()).withArguments(
                "installDist", ":subproject:installDist", "--init-script", init.toString(), "--offline",
            ).build()
            assertNotNull(result.task(":installDist")); assertNotNull(result.task(":subproject:installDist"))
            assertTrue(result.tasks.none { it.path.contains("test", ignoreCase = true) }, result.tasks.toString())
        } finally { deleteTree(root) }
    }

    @Test fun `worker init script inserts Google EU Maven Central mirror before mavenCentral and keeps fallback portal`() {
        val root = testDir("worker-maven-mirror-policy")
        try {
            Files.writeString(root.resolve("settings.gradle"), """
                rootProject.name = 'fixture'
                dependencyResolutionManagement {
                    repositories {
                        mavenCentral()
                    }
                }
                gradle.settingsEvaluated { s ->
                    println('PLUGIN_REPOS=' + s.pluginManagement.repositories.collect { it.name + ':' + it.url }.join(','))
                    println('DRM_REPOS=' + s.dependencyResolutionManagement.repositories.collect { it.name + ':' + it.url }.join(','))
                }
            """.trimIndent())
            Files.writeString(root.resolve("build.gradle"), """
                buildscript {
                    repositories {
                        mavenCentral()
                    }
                    println('BUILDSCRIPT_DURING_EVAL=' + repositories.collect { it.name + ':' + it.url }.join(','))
                }
                repositories {
                    mavenCentral()
                }
                println('PROJECT_DURING_EVAL=' + repositories.collect { it.name + ':' + it.url }.join(','))
                tasks.register('printRepos') {
                    doLast {
                        println('BUILDSCRIPT_REPOS=' + buildscript.repositories.collect { it.name + ':' + it.url }.join(','))
                        println('PROJECT_REPOS=' + repositories.collect { it.name + ':' + it.url }.join(','))
                    }
                }
            """.trimIndent())
            val init = root.resolve("worker.init.gradle")
            Files.writeString(init, requireNotNull(javaClass.getResource("/worker-jvm.init.gradle")).readText())
            val env = System.getenv().toMutableMap().apply { remove("LAB_MAVEN_CENTRAL_MIRROR") }
            val result = GradleRunner.create().withProjectDir(root.toFile()).withEnvironment(env).withArguments(
                "printRepos", "--init-script", init.toString(), "--offline",
            ).build()
            val expectedMirror = "googleCentralMirror:https://maven-central-eu.storage-download.googleapis.com/maven2"
            assertContains(result.output, "PLUGIN_REPOS=$expectedMirror,Gradle Central Plugin Repository:")
            assertContains(result.output, "DRM_REPOS=$expectedMirror,MavenRepo:https://repo.maven.apache.org/maven2/")
            assertContains(result.output, "BUILDSCRIPT_DURING_EVAL=$expectedMirror,MavenRepo:https://repo.maven.apache.org/maven2/")
            assertContains(result.output, "PROJECT_DURING_EVAL=$expectedMirror,MavenRepo:https://repo.maven.apache.org/maven2/")
            assertContains(result.output, "BUILDSCRIPT_REPOS=$expectedMirror,MavenRepo:https://repo.maven.apache.org/maven2/")
            assertContains(result.output, "PROJECT_REPOS=$expectedMirror,MavenRepo:https://repo.maven.apache.org/maven2/")

            val disabled = GradleRunner.create().withProjectDir(root.toFile())
                .withEnvironment(env + ("LAB_MAVEN_CENTRAL_MIRROR" to ""))
                .withArguments("printRepos", "--init-script", init.toString(), "--offline")
                .build()
            assertFalse(disabled.output.contains("googleCentralMirror"), disabled.output)
        } finally { deleteTree(root) }
    }
}
