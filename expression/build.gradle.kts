plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":function"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
}

tasks.named<Test>("test") {
    // The kernel tests read the native expression fixtures from the root project.
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v47/expression"))
}
