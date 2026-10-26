plugins {
    id("ladybug4j.jvm")
}

dependencies {
    implementation(project(":common"))
    testImplementation(testFixtures(project(":common")))
}
