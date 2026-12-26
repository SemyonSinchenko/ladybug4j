plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":catalog"))
    implementation(project(":storage"))
}
