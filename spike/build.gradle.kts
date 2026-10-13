plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
}

dependencies {
    implementation(libs.arrow.memory.core)
    implementation(libs.arrow.memory.unsafe)
    implementation(libs.arrow.vector)
    implementation(libs.janino)
}
