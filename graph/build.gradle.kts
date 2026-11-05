plugins {
    id("ladybug4j.jvm")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":catalog"))
    implementation(project(":storage"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":catalog")))
    testImplementation(testFixtures(project(":storage")))
}
