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

include("parser")
include("benchmark")

// One subproject and root package per native layer, plus the JVM-specific
// codegen execution backend. The layer order here mirrors the native
// dependency direction.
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
