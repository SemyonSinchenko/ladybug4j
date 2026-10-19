plugins {
    id("ladybug4j.jvm")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":catalog"))
    implementation(project(":storage"))
}
