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
        // The project's own modules resolve only from the build-local repository the build
        // publishes to (`publishAllPublicationsToBuildRepository`); only :main:publicationCheck
        // resolves them, every other use is a project dependency.
        exclusiveContent {
            forRepository { maven { name = "build"; url = uri("build/repo") } }
            filter { includeGroup("io.github.semyonsinchenko") }
        }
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
include("expression")
include("processor")
include("graph")
include("main")
include("tools")
include("codegen")
include("regex")
// Byte-source plugins: optional modules no engine module depends on.
include("s3")
include("webhdfs")
// The Arrow Java adapter: an optional module over the engine's own C Data export.
include("arrow")
include("bolt")
include("server")
// The published bill of materials (java-platform); see build-logic PublishPlugin.
include("bom")

rootProject.name = "ladybug4j"
