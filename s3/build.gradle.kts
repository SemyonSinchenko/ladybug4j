plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

description = "Ladybug4j S3 byte source: reads s3:// locations with SigV4-signed ranged GETs over the JDK HTTP client"

// A plugin, not part of the engine: no core module depends on it, and the distributable jar does
// not carry it. It needs nothing beyond the JDK and the storage SPI.
dependencies {
    api(project(":storage"))
    api(project(":common"))
    testImplementation(project(":main"))
    testImplementation(project(":arrow"))
    testImplementation(testFixtures(project(":common")))
}

tasks.named<Test>("test") {
    // The end-to-end test opens a database through the public API, which checks the required JVM
    // options (Arrow's direct buffers).
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
}
