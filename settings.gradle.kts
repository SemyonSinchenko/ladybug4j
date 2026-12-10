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

// Stage-01 subprojects (design D1): the feasibility spike, the grammar home,
// and the Python benchmark harness packaging.
include("spike")
include("parser")
include("benchmark")

// Stage-02 subprojects (design D1 of 02-mirror-ladybug-contracts): one
// subproject and root package per native layer, plus the JVM-specific
// codegen execution backend. The layer order here mirrors the native
// dependency direction recorded in the design's default-deny edge table.
include("common")
include("binder")
include("catalog")
include("function")
include("planner")
include("optimizer")
include("storage")
include("transaction")
include("expression")
include("processor")
include("graph")
include("main")
include("tools")
include("codegen")
include("re2j")

rootProject.name = "ladybug4j"
