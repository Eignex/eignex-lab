// Prefer Google's Maven Central mirror on CI so cold-cache and dependency-bump requests avoid
// Maven Central rate limits on shared runner IPs, while keeping mavenCentral() behind it as fallback.
val googleCentralMirrorUrl = "https://maven-central.storage-download.googleapis.com/maven2"

fun RepositoryHandler.createCentralMirror() = maven {
    name = "googleCentralMirror"
    url = uri(googleCentralMirrorUrl)
    mavenContent {
        releasesOnly()
    }
    content {
        excludeModule("com.eignex", "kbuild")
        excludeModule("com.eignex", "kbuild-platform")
        excludeModule("com.eignex", "lab-bench")
        excludeModule("org.minizinc", "minizinc")
        excludeModule(
            "org.gradle.toolchains.foojay-resolver-convention",
            "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin",
        )
        excludeModule("org.gradle.toolchains", "foojay-resolver")
        excludeGroupByRegex("com\\.android.*")
        excludeGroupByRegex("androidx\\..*")
        excludeGroupByRegex("org\\.gradle\\.kotlin.*")
        excludeGroupByRegex("gradle\\.plugin\\..*")
    }
}

fun RepositoryHandler.prependCentralMirror() {
    if (findByName("googleCentralMirror") != null) return
    val mirror = createCentralMirror()
    remove(mirror)
    addFirst(mirror)
}

fun RepositoryHandler.insertCentralMirrorBeforeMavenCentral() {
    if (findByName("googleCentralMirror") != null) return
    val index = indexOfFirst { repo ->
        repo is MavenArtifactRepository &&
            repo.url.toString().removeSuffix("/") == "https://repo.maven.apache.org/maven2"
    }
    if (index < 0) return
    val mirror = createCentralMirror()
    remove(mirror)
    add(index, mirror)
}

gradle.beforeSettings {
    val repos = pluginManagement.repositories
    repos.prependCentralMirror()
    // Adding a repository in beforeSettings suppresses Gradle's implicit Plugin Portal default;
    // keep it as a fallback only when settings declares no plugin repositories of its own.
    val fallbackPortal = repos.gradlePluginPortal()
    repos.whenObjectAdded {
        if (this !== fallbackPortal) {
            repos.remove(fallbackPortal)
        }
    }
}

gradle.settingsEvaluated {
    dependencyResolutionManagement.repositories.insertCentralMirrorBeforeMavenCentral()
}

gradle.projectsEvaluated {
    allprojects {
        buildscript.repositories.insertCentralMirrorBeforeMavenCentral()
        repositories.insertCentralMirrorBeforeMavenCentral()
    }
}
