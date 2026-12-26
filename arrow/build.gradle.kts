plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

description = "Ladybug4j Arrow Java adapter: reads query results as Arrow Java vectors through the engine's Arrow C stream export"

// Optional: no engine module depends on it, and the distributable jar does not carry it. Arrow
// Java imports the engine's C Data export; it never owns engine bytes.
dependencies {
    api(project(":main"))
    api(libs.arrow.c.data)
    api(libs.arrow.vector)
    api(libs.arrow.memory.core)
    // Arrow finds its allocation manager by reflection; module-info requires it.
    implementation(libs.arrow.memory.unsafe)
    // Routes Arrow's SLF4J calls into java.util.logging, where the engine logs too.
    runtimeOnly(libs.slf4j.jdk14)
    testImplementation(testFixtures(project(":common")))
}

tasks.named<Test>("test") {
    // Arrow Java's memory module reads direct buffers through java.nio internals.
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
}
