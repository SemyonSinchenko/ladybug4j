plugins {
    id("ladybug4j.jvm")
    antlr
}

dependencies {
    implementation(project(":common"))
    antlr(libs.antlr4)
    implementation(libs.antlr4.runtime)
}

sourceSets.named("main") {
    antlr {
        // Same directory layout as the upstream native tree.
        setSrcDirs(listOf("src/antlr4"))
    }
}

tasks.withType<org.gradle.api.plugins.antlr.AntlrTask>().configureEach {
    arguments = listOf("-package", "io.github.semyonsinchenko.ladybug4j.parser.antlr", "-no-listener", "-visitor")
}
