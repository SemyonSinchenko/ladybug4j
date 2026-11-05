plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    implementation(project(":graph"))
    implementation(project(":binder"))
    implementation(project(":catalog"))
    implementation(project(":function"))
    implementation(project(":planner"))
    implementation(project(":storage"))
    implementation(project(":transaction"))
    implementation(project(":expression"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    // The hash-table layout test wraps table buffers as Arrow vectors without copying.
    testImplementation(libs.arrow.memory.core)
    testImplementation(libs.arrow.vector)
    testFixturesImplementation(project(":common"))
    testFixturesImplementation(project(":binder"))
    testFixturesImplementation(project(":function"))
    testFixturesImplementation(project(":expression"))
    testFixturesImplementation(project(":storage"))
    testFixturesImplementation(project(":transaction"))
    testFixturesImplementation(testFixtures(project(":common")))
    // In-memory tables and their catalog, behind the storage read contracts.
    testFixturesApi(project(":catalog"))
    testFixturesApi(testFixtures(project(":catalog")))
    testFixturesApi(testFixtures(project(":storage")))
}
