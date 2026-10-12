pluginManagement {
    // Convention plugins live in this included build so every subproject shares
    // one toolchain, flag, and lock configuration.
    includeBuild("build-logic")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

// Stage-01 subprojects (design D1). Later roadmap stages add their own
// subproject here when the native-shaped module is born.
include("spike")
include("parser")
include("benchmark")

rootProject.name = "ladybug4j"
