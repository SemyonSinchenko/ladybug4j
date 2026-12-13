plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(libs.arrow.memory.core)
    implementation(libs.arrow.memory.unsafe)
    implementation(libs.arrow.vector)
}

tasks.named<Test>("test") {
    // Arrow Java IPC reads and writes buffers through direct NIO buffers (nested IPC readiness tests).
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
    // ContractSurfaceTest hashes and scans the contract sources and list files byte for byte.
    inputs.dir(layout.projectDirectory.dir("src/main/java/io/github/semyonsinchenko/ladybug4j/common/contract"))
        .withPropertyName("contractSources")
    // TypesTest and NativeFormatTest map every provenance value to a change in the history index.
    inputs.file(rootProject.layout.projectDirectory.file("openspec/history/changes.md")).withPropertyName("changeIndex")
    inputs.dir(rootProject.layout.projectDirectory.dir("openspec/changes")).withPropertyName("changes")
}
