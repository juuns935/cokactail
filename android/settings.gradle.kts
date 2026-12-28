pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "cokacremote-android"
include(":viewer")
// Throwaway tests for a host on Android.
include(":h0", ":h0probe")
project(":h0").projectDir = file("h0/app")
project(":h0probe").projectDir = file("h0/probe")
