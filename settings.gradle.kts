pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        exclusiveContent {
            forRepository { maven { url = uri("https://jitpack.io") } }
            filter {
                includeModule("com.github.MuntashirAkon", "libadb-android")
                includeModule("com.github.MuntashirAkon.spake2-java", "spake2-android")
            }
        }
    }
}
rootProject.name = "EyeProjector"
include(":hostprobe", ":protocol", ":directhost", ":directrg")
