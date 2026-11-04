import java.time.Duration

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    implementation(project(":catalog"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":catalog")))
    // In-memory node and relationship tables behind the storage read contracts, for tests only.
    testFixturesApi(project(":catalog"))
    testFixturesApi(testFixtures(project(":catalog")))
    testFixturesImplementation(project(":common"))
    // Nested in-memory columns are built from the common nested test values and frozen and
    // scanned through the shared nested copy operations.
    testFixturesImplementation(testFixtures(project(":common")))
    testFixturesImplementation(project(":function"))
}

// Stage-16 page-access probe on the mid-scale fixture: a bounded local measurement, not in check.
tasks.register<JavaExec>("pageAccessProbe") {
    group = "verification"
    description = "Runs the bounded page-access mechanism probe on the mid-scale fixture."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.semyonsinchenko.ladybug4j.storage.PageAccessProbe")
    workingDir = projectDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    timeout.set(Duration.ofMinutes(10))
}
