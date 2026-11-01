plugins {
    id("ladybug4j.jvm")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    testFixturesImplementation(project(":common"))
}
