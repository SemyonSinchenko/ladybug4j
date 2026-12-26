plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
}

description = "Ladybug4j Bolt protocol: serves query results to Bolt drivers over a byte channel the host provides"

// A plugin, not part of the engine: no core module depends on it, and the distributable jar does
// not carry it. It uses the public API and the result-format SPI, and nothing beyond the JDK.
dependencies {
    api(project(":main"))
    api(project(":common"))
    api(project(":processor"))
    testImplementation(testFixtures(project(":common")))
}
