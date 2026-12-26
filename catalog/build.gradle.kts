plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
    `java-test-fixtures`
}

dependencies {
    api(project(":common"))
    testFixturesImplementation(project(":common"))
}
