import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.zip.ZipFile

// Capacity grants and the cloud providers' capacity control: what the coordinator signs, what the cloud functions verify
// before they open or close a pool, and the provider API calls both the functions and the Mac's capacity adapter make.
// The functions run on the providers' Java 21 runtimes, so this module targets Java 21 and depends on JSON alone.
plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(25)
    compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    api(libs.serialization.json)
    // The Cloud Functions runtime supplies the Functions Framework.
    compileOnly(libs.gcp.functions)
    testImplementation(libs.gcp.functions)
    testImplementation(platform(libs.junit.bom))
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// Byte-for-byte reproducible packages, so Terraform's source hash changes only when the functions do.
val functionsDir = rootProject.layout.buildDirectory.dir("capacity-functions")

// Cloud Functions' Java buildpack deploys a single self-contained jar at the source root; the runtime supplies the
// Functions Framework, which is compileOnly here.
val gcpCapacityJar by tasks.registering(Jar::class) {
    archiveFileName.set("gcp-capacity-functions.jar")
    destinationDirectory.set(layout.buildDirectory.dir("gcp"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.map { it.output })
    from(configurations.runtimeClasspath.map { files -> files.map { zipTree(it) } }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/*/module-info.class", "module-info.class")
    }
}
val gcpCapacityFunctions by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Package the GCP capacity renewal and expiry functions (java21) for deploy/infra/gcp."
    archiveFileName.set("gcp-capacity-functions.zip")
    destinationDirectory.set(functionsDir)
    from(gcpCapacityJar)
}

val capacityFunctions by tasks.registering {
    group = "distribution"
    description = "Package the GCP capacity functions into build/capacity-functions."
    dependsOn(gcpCapacityFunctions)
}

// The package holds the handlers Terraform names, compiled for the runtime's Java 21.
val verifyCapacityFunctions by tasks.registering {
    group = "verification"
    description = "Check that the capacity function package holds its handlers as Java 21 classes."
    val gcp = gcpCapacityFunctions.flatMap { it.archiveFile }
    inputs.files(gcp)
    doLast {
        fun major(bytes: ByteArray) = ((bytes[6].toInt() and 0xff) shl 8) or (bytes[7].toInt() and 0xff)
        ZipFile(gcp.get().asFile).use { zip ->
            val entry = zip.entries().asSequence().single()
            check(entry.name == "gcp-capacity-functions.jar") { "the GCP source holds ${entry.name}" }
            val jar = File(temporaryDir, entry.name).apply { zip.getInputStream(entry).use { input -> outputStream().use { input.copyTo(it) } } }
            ZipFile(jar).use { classes ->
                for (handler in listOf("GcpRenewFunction", "GcpExpireFunction")) {
                    val entry = checkNotNull(classes.getEntry("com/eignex/lab/cloud/gcp/$handler.class")) { "$handler missing" }
                    check(major(classes.getInputStream(entry).readBytes()) == 65) { "$handler is not a Java 21 class" }
                }
                check(classes.getEntry("kotlin/Unit.class") != null) { "the GCP jar lacks the Kotlin runtime" }
                check(classes.getEntry("com/google/cloud/functions/HttpFunction.class") == null) { "the GCP jar bundles the Functions Framework" }
            }
        }
    }
}
tasks.check { dependsOn(verifyCapacityFunctions) }
