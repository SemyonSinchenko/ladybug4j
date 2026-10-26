plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    implementation(project(":binder"))
    implementation(project(":function"))
    implementation(project(":planner"))
    implementation(project(":expression"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    testFixturesImplementation(project(":common"))
    testFixturesImplementation(project(":binder"))
    testFixturesImplementation(project(":function"))
    testFixturesImplementation(testFixtures(project(":common")))
}
