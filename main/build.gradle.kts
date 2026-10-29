import java.time.Duration

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    application
}

dependencies {
    implementation(project(":common"))
    implementation(project(":parser"))
    implementation(project(":binder"))
    implementation(project(":catalog"))
    implementation(project(":function"))
    implementation(project(":planner"))
    implementation(project(":optimizer"))
    implementation(project(":storage"))
    implementation(project(":transaction"))
    implementation(project(":expression"))
    implementation(project(":processor"))
    implementation(project(":graph"))
    implementation(project(":codegen"))
    implementation(project(":tools"))
    implementation(libs.arrow.c.data)
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    testImplementation(testFixtures(project(":processor")))
    testImplementation(testFixtures(project(":codegen")))
}

application {
    applicationName = "ladybug4j"
    mainClass = "io.github.semyonsinchenko.ladybug4j.main.Launcher"
    applicationDefaultJvmArgs =
        listOf(
            "--add-modules",
            "jdk.incubator.vector",
            "--enable-native-access=ALL-UNNAMED",
            "--add-opens=java.base/java.nio=ALL-UNNAMED")
}

val writeSupportMatrix = tasks.register<JavaExec>("writeSupportMatrix") {
    group = "build"
    description = "Writes the committed deterministic support matrix (support-matrix.json at the repo root)."
    classpath(sourceSets.named("main").get().runtimeClasspath)
    mainClass = "io.github.semyonsinchenko.ladybug4j.main.SupportMatrix"
    args(layout.projectDirectory.file("../support-matrix.json").asFile.absolutePath)
}

// NativeProcessGateTest scans the compiled main, test, and test-fixture classes of every Java
// subproject. Resolved lazily so every project is configured; only source sets with Java
// sources are listed, so a listed directory that is missing at test time is a real gap.
val scannedSourceSets = setOf("main", "test", "testFixtures")
val scannedClassDirs = provider {
    rootProject.subprojects
        .filter { it.pluginManager.hasPlugin("java") }
        .flatMap { subproject ->
            subproject.extensions.getByType<SourceSetContainer>()
                .filter { it.name in scannedSourceSets && !it.java.isEmpty }
                .map { it.java.destinationDirectory.get().asFile }
        }
}

// ExhaustiveSwitchArchitectureTest analyzes the hand-written main sources of every Java subproject;
// generated source directories under a build directory are excluded.
val scannedSourceRoots = provider {
    rootProject.subprojects
        .filter { it.pluginManager.hasPlugin("java") }
        .flatMap { subproject ->
            val buildDir = subproject.layout.buildDirectory.get().asFile
            subproject.extensions.getByType<SourceSetContainer>().getByName("main").java.srcDirs
                .filter { it.isDirectory && !it.startsWith(buildDir) }
        }
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(10)
    // Arrow C Data export loads its JNI library and wraps C structs as direct buffers; the release
    // stress test calls pthread through FFM.
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.nio=ALL-UNNAMED")
    dependsOn(provider {
        rootProject.subprojects
            .filter { it.pluginManager.hasPlugin("java") }
            .flatMap { subproject ->
                subproject.extensions.getByType<SourceSetContainer>()
                    .filter { it.name in scannedSourceSets }
                    .map { subproject.tasks.named(it.classesTaskName) }
            }
    })
    // Declared as inputs so a change in any scanned module reruns the gate instead of UP-TO-DATE.
    inputs.files(scannedClassDirs)
        .withPropertyName("scannedClassDirs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(scannedSourceRoots)
        .withPropertyName("scannedSourceRoots")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dladybug4j.scanSourceRoots=" + scannedSourceRoots.get().joinToString(File.pathSeparator))
    })
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dladybug4j.scanClassDirs=" + scannedClassDirs.get().joinToString(File.pathSeparator))
    })
    // The catalog-backed binder and planner acceptance tests read the oracle corpus, the catalog fixtures, and
    // the benchmark queries from the root project.
    systemProperty("ladybug4j.rootDir", rootDir.absolutePath)
    systemProperty("ladybug4j.updateGoldens", System.getProperty("ladybug4j.updateGoldens", "false"))
    // The stage-18 differential tests run a short seeded budget by default; maintainers raise it.
    systemProperty("ladybug4j.differentialSeeds", System.getProperty("ladybug4j.differentialSeeds", "200"))
    inputs.dir(rootProject.layout.projectDirectory.dir("benchmark/harness/workload/queries"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v47/binder"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v47/catalog"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v47/planner"))
    // SupportMatrixTest compares the generator output with the committed matrix byte for byte.
    inputs.file(rootProject.layout.projectDirectory.file("support-matrix.json"))
}
