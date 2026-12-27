plugins {
    `java-platform`
    id("ladybug4j.publish")
}

description = "Ladybug4j bill of materials: the module versions and the third-party versions they were tested with"

// Every published runtime module, and every third-party artifact on the runtime classpath of the
// main module or the Arrow Java adapter at its locked version. `:main:publicationCheck` fails when either list drifts.
val publishedModules = listOf(
    "common", "parser", "binder", "catalog", "function", "planner", "optimizer", "storage",
    "expression", "processor", "graph", "main", "tools", "codegen", "regex", "s3", "webhdfs", "arrow", "bolt",
)

dependencies {
    constraints {
        for (module in publishedModules) {
            api(project(":$module"))
        }
        api(libs.arrow.c.data)
        api(libs.arrow.format)
        api(libs.arrow.memory.core)
        api(libs.arrow.memory.unsafe)
        api(libs.arrow.vector)
        api(libs.antlr4.runtime)
        api(libs.flatbuffers.java)
        api(libs.jackson.annotations)
        api(libs.jackson.core)
        api(libs.jackson.databind)
        api(libs.slf4j.api)
        api(libs.slf4j.jdk14)
    }
}
