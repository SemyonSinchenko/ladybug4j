plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    implementation(project(":function"))
    implementation(project(":expression"))
    implementation(project(":processor"))
    implementation(libs.janino)
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    testImplementation(testFixtures(project(":processor")))
    "jmhImplementation"(testFixtures(project(":processor")))
}
