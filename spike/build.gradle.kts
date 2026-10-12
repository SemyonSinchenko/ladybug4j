plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    application
}

dependencies {
    implementation(libs.arrow.memory.core)
    implementation(libs.arrow.memory.unsafe)
    implementation(libs.arrow.vector)
    implementation(libs.janino)
}

application {
    mainClass = "io.github.semyonsinchenko.ladybug4j.spike.Launcher"
    applicationDefaultJvmArgs = listOf("--add-modules", "jdk.incubator.vector")
}
