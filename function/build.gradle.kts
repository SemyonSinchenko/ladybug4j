plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    testImplementation(testFixtures(project(":common")))
    testFixturesImplementation(project(":common"))
    testImplementation(libs.arrow.memory.core)
    testImplementation(libs.arrow.memory.unsafe)
}

tasks.named<Test>("test") {
    // The kernel and hash tests read native fixtures from the root project.
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/expression"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/string-kernels"))
    inputs.file(
        rootProject.layout.projectDirectory.file(
            "fixtures/native-v49/pipeline/pipeline-fixture-manifest.json"
        )
    )
}
