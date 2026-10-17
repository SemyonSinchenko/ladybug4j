plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
}

dependencies {
    implementation(libs.arrow.memory.core)
    implementation(libs.arrow.memory.unsafe)
    implementation(libs.arrow.vector)
    implementation(libs.janino)

    // Stage 05: spike is test-only build support; its smoke tests exercise the
    // production memory boundary that now lives in :common.
    testImplementation(project(":common"))
}
