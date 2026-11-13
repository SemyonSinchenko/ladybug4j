import org.gradle.process.CommandLineArgumentProvider
import java.time.Duration

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    implementation(project(":catalog"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":catalog")))
    // In-memory node and relationship tables behind the storage read contracts, for tests only.
    testFixturesApi(project(":catalog"))
    testFixturesApi(testFixtures(project(":catalog")))
    testFixturesImplementation(project(":common"))
    // Nested in-memory columns are built from the common nested test values and frozen and
    // scanned through the shared nested copy operations.
    testFixturesImplementation(testFixtures(project(":common")))
    testFixturesImplementation(project(":function"))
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

// Block bit-unpacking routines are generated at build time from one layout definition
// (change 124.9, design D8).
val unpackGen: SourceSet = sourceSets.create("unpackGen")

val generatedBlockUnpack = layout.buildDirectory.dir("generated/sources/unpack/java/main")
sourceSets["main"].java.srcDir(generatedBlockUnpack)

val generateBlockUnpack =
    tasks.register<JavaExec>("generateBlockUnpack") {
        group = "build"
        description = "Generates the block bit-unpacking routines"
        classpath = unpackGen.runtimeClasspath
        mainClass.set("io.github.semyonsinchenko.ladybug4j.storage.BlockUnpackGenerator")
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(generatedBlockUnpack.get().asFile.absolutePath)
        })
        inputs.files(unpackGen.runtimeClasspath).withPropertyName("generatorClasspath")
        outputs.dir(generatedBlockUnpack)
    }

tasks.named<JavaCompile>("compileJava") {
    dependsOn(generateBlockUnpack)
}
