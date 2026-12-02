pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Robolectric's Android for the unit tests (app/build.gradle.kts, robolectricAndroid),
        // from Google's copy of Maven Central first: Central itself refused this machine for hours
        // on 2 Dec 2026 (HTTP 429) after every test run had fetched these jars afresh.
        exclusiveContent {
            forRepository {
                maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
            }
            filter { includeModule("org.robolectric", "android-all-instrumented") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "nexus-music-android"
include(":app")
