plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
}

dependencies {
    implementation(project(":common"))
    testImplementation(libs.arrow.memory.core)
    testImplementation(libs.arrow.memory.unsafe)
}
