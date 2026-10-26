plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
}

dependencies {
    implementation(project(":common"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(libs.arrow.memory.core)
    testImplementation(libs.arrow.memory.unsafe)
}
