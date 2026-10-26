import java.time.Duration

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.jmh")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":catalog"))
    testImplementation(testFixtures(project(":common")))
}

// Stage-16 page-access probe on the mid-scale fixture: a bounded local measurement, not in check.
tasks.register<JavaExec>("pageAccessProbe") {
    group = "verification"
    description = "Runs the bounded page-access mechanism probe on the mid-scale fixture."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("io.github.semyonsinchenko.ladybug4j.storage.PageAccessProbe")
    workingDir = projectDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    timeout.set(Duration.ofMinutes(10))
}
