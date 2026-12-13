pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "org.jetbrains.kotlin.plugin.compose") {
                val version = requireNotNull(requested.version)
                useModule("org.jetbrains.kotlin:compose-compiler-gradle-plugin:$version")
            }
        }
    }
    repositories {
        google()
        val central = mavenCentral()
        gradlePluginPortal()
        // Resolve Kotlin's plugin artifacts from their publishing repository.
        exclusiveContent {
            forRepositories(central)
            filter { includeGroupByRegex("org\\.jetbrains\\.kotlin(?:\\..*)?") }
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Weather Auto"
include(":app")
