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
        maven("https://maven-other.tuya.com/repository/maven-releases/")   // Tuya App SDK
        maven("https://maven-other.tuya.com/repository/maven-commercial-releases/")   // Tuya App SDK 7.x
        google()
        mavenCentral()
    }
}
rootProject.name = "smartlife"
include(":app")
