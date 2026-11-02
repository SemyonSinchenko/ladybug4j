import java.time.Duration

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
}

dependencies {
    implementation(libs.arrow.memory.core)
    implementation(libs.arrow.memory.unsafe)
    implementation(libs.arrow.vector)
    implementation(libs.janino)

    // Stage 05: spike is test-only build support; its smoke tests exercise the
    // production memory boundary that now lives in :common.
    testImplementation(project(":common"))
}

// Change 104: the execution-model spike lives in the `jmh` source set and depends on no engine
// module. The tests check every variant against the row reference, so they see the jmh classes.
val jmhSourceSet = sourceSets.named("jmh")
sourceSets.named("test") {
    compileClasspath += jmhSourceSet.get().output + jmhSourceSet.get().compileClasspath
    runtimeClasspath += jmhSourceSet.get().output + jmhSourceSet.get().runtimeClasspath
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(10)
}

// The executable benchmark jar of the remote session (change 104 design D4 phase 0): JMH and the
// spike in one jar, so the session pins `java -jar` with taskset instead of running Gradle.
tasks.register<Jar>("jmhJar") {
    group = "benchmark"
    description = "Builds spike/build/libs/spike-jmh.jar: the spike benchmarks with JMH as main class."
    archiveFileName = "spike-jmh.jar"
    from(jmhSourceSet.map { it.output })
    from(jmhSourceSet.map { set -> set.runtimeClasspath.filter { it.isFile }.map { zipTree(it) } }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    manifest {
        attributes("Main-Class" to "org.openjdk.jmh.Main", "Enable-Native-Access" to "ALL-UNNAMED")
    }
}
