plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

description = "Ladybug4j WebHDFS byte source: reads webhdfs:// and swebhdfs:// locations (HDFS, and Apache Ozone through its HttpFS gateway) over the JDK HTTP client"

// A plugin, not part of the engine: only main's support registry reads it, statically; the
// distributable jar does not carry it. It needs nothing beyond the JDK and the storage SPI.
dependencies {
    api(project(":storage"))
    api(project(":common"))
    testImplementation(project(":main"))
    testImplementation(project(":arrow"))
}

tasks.named<Test>("test") {
    // The end-to-end test opens a database through the public API, which checks the required JVM
    // options (Arrow's direct buffers).
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
}
