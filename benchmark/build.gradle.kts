import java.time.Duration
import java.util.jar.JarFile
import org.gradle.api.tasks.Exec

// Python harness packaging and the native fixture / oracle tooling drivers.
// All scripts are stdlib-only Python; the native binary is a test/oracle tool
// that lives in the gitignored build cache, never in a distribution.
//
// The Java source set holds the single-query profiler (`profileQuery`) and the LDBC SF0.1
// compatibility check (`ldbcCompatibility`). benchmark is a build-support project outside the
// runtime dependency-edge table, so it may depend on :main.

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
}

dependencies {
    implementation(project(":main"))
    implementation(project(":codegen"))
    // The profiler reads each result batch to the end.
    implementation(project(":processor"))
    // Diagnostic IDs of unsupported queries and internal IDs of result rows.
    implementation(project(":common"))
    // Native timestamp value text for result comparison.
    implementation(project(":function"))
    // The engine option optimizer.rules names opt-in optimizer rules.
    implementation(project(":optimizer"))
    // The benchmark runner reads the database header's storage version.
    implementation(project(":storage"))
    // The benchmark runner imports and drains the engine's Arrow C Data stream export with Arrow
    // Java, as a foreign consumer; the engine itself carries no Arrow library.
    implementation(libs.arrow.c.data)
    implementation(libs.arrow.vector)
    implementation(libs.arrow.memory.core)
    // Arrow finds its allocation manager by reflection.
    runtimeOnly(libs.arrow.memory.unsafe)
    runtimeOnly(libs.slf4j.jdk14)
    // In-memory result batches for the rendering tests.
    testImplementation(testFixtures(project(":processor")))
}

// The one committed harness configuration (session-tunable constants) rides in the main resources,
// so the runner, its forks and the benchmark jar read it from the classpath (HarnessConfig).
tasks.named<ProcessResources>("processResources") {
    from(layout.projectDirectory.file("harness/harness-config.json")) {
        into("io/github/semyonsinchenko/ladybug4j/benchmark")
    }
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(5)
    // Arrow C Data export and import wrap C structs as direct buffers.
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
    systemProperty("ladybug4j.rootDir", rootDir.absolutePath)
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/optimizer"))
    inputs.file(layout.projectDirectory.file("perf/ladybug4j.jfc"))
    inputs.file(layout.projectDirectory.file("harness/datasets/datasets-manifest.json"))
}

tasks.register<JavaExec>("profileQuery") {
    group = "benchmark"
    description = "Profiles one query with JFR: -Pdb=<path> -Pquery=<text|@file> [-Pcodegen=<mode>] [-Pwarmups=<n>]."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("io.github.semyonsinchenko.ladybug4j.benchmark.QueryProfiler")
    // Relative -Pdb and @file paths resolve against the repository root.
    workingDir = rootDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    timeout.set(Duration.ofMinutes(10))
    doFirst {
        for (name in listOf("db", "query")) {
            if (!project.hasProperty(name)) {
                throw GradleException("profileQuery: missing required property -P$name")
            }
        }
        args("--db", project.property("db").toString())
        args("--query", project.property("query").toString())
        project.findProperty("codegen")?.let { args("--codegen", it.toString()) }
        project.findProperty("warmups")?.let { args("--warmups", it.toString()) }
        args("--settings", layout.projectDirectory.file("perf/ladybug4j.jfc").asFile.absolutePath)
        args("--perf-dir", rootProject.layout.buildDirectory.dir("perf").get().asFile.absolutePath)
    }
}

// Not part of check: it needs a database built by `make ldbc-dataset`, which check never builds.
tasks.register<JavaExec>("ldbcCompatibility") {
    group = "benchmark"
    description = "Compares results on the LDBC SF0.1 database with the recorded native results: -Pdb=<path> [-Pthreads=<n,...>] [-PexecutionRegion=false]."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("io.github.semyonsinchenko.ladybug4j.benchmark.LdbcCompatibility")
    // A relative -Pdb resolves against the repository root.
    workingDir = rootDir
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    timeout.set(Duration.ofMinutes(30))
    doFirst {
        if (!project.hasProperty("db")) {
            throw GradleException("ldbcCompatibility: missing required property -Pdb")
        }
        args("--db", project.property("db").toString())
        args("--manifest", rootProject.file("benchmark/harness/datasets/datasets-manifest.json").absolutePath)
        project.findProperty("threads")?.let { args("--threads", it.toString()) }
        project.findProperty("executionRegion")?.let { args("--execution-region", it.toString()) }
    }
}

// The benchmark jar is the fat jar's content plus the benchmark runner.
// It lives here so :main never references benchmark; :main:fatJar is only an input. Resolved
// lazily, because :main is configured after this project.
val mainFatJar = provider { project(":main").tasks.named<Jar>("fatJar").get() }
val copiedManifestAttributes = listOf("Multi-Release", "Enable-Native-Access", "Implementation-Version")
// The runner imports results with Arrow Java, a consumer of the engine's C Data export that the fat
// jar does not carry: the bench jar adds it, its license and notice files kept per artifact.
val consumerGroups = setOf("org.apache.arrow", "com.fasterxml.jackson.core", "org.slf4j")
val consumerMetadata = listOf("META-INF/LICENSE*", "META-INF/NOTICE*")

fun Jar.benchmarkJar() {
    archiveBaseName = "ladybug4j"
    archiveClassifier = "bench"
    dependsOn(":main:fatJar")
    inputs.files(mainFatJar.map { it.archiveFile }).withPropertyName("fatJar")
    from(mainFatJar.map { jar -> zipTree(jar.archiveFile) }) { exclude("META-INF/MANIFEST.MF") }
    from(sourceSets.named("main").map { it.output })
    val consumerJars = configurations.named("runtimeClasspath").get().incoming.artifacts.artifacts
        .filter { (it.id.componentIdentifier as? org.gradle.api.artifacts.component.ModuleComponentIdentifier)?.group in consumerGroups }
        .map { it.file }
        .sortedBy { it.name }
    inputs.files(consumerJars).withPropertyName("consumerJars")
    for (consumerJar in consumerJars) {
        from(zipTree(consumerJar)) {
            exclude(
                "module-info.class", "META-INF/versions/*/module-info.class", "META-INF/MANIFEST.MF",
                "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
            )
            exclude(consumerMetadata)
        }
        from(zipTree(consumerJar)) {
            include(consumerMetadata)
            into("META-INF/consumer-licenses/${consumerJar.nameWithoutExtension}")
        }
    }
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    manifest {
        attributes(
            "Main-Class" to "io.github.semyonsinchenko.ladybug4j.benchmark.BenchmarkRunner",
            // Arrow Java's memory module reads direct buffers through java.nio internals.
            "Add-Opens" to "java.base/java.nio",
        )
    }
    doFirst {
        // The fat jar's manifest is the one source of the launch attributes.
        val fatJarManifest = JarFile(mainFatJar.get().archiveFile.get().asFile).use { it.manifest.mainAttributes }
        for (name in copiedManifestAttributes) {
            val value = fatJarManifest.getValue(name)
                ?: throw GradleException("the fat jar manifest has no $name attribute")
            manifest.attributes(mapOf(name to value))
        }
    }
}

val fatJarWithBenchmark = tasks.register<Jar>("fatJarWithBenchmark") {
    group = "build"
    description = "Builds ladybug4j-<version>-bench.jar: the fat jar plus the benchmark runner as its main class."
    benchmarkJar()
}

// A second, independent build of the same jar for the reproducibility check.
val benchmarkJarRebuild = tasks.register<Jar>("benchmarkJarRebuild") {
    description = "Builds the benchmark jar a second time into build/bench-rebuild for checkBenchmarkJar."
    benchmarkJar()
    destinationDirectory = layout.buildDirectory.dir("bench-rebuild")
    mustRunAfter(fatJarWithBenchmark)
}

val benchmarkJarLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }

// Whether :main:fatJar pulls in a benchmark jar task, from the task graph once it is ready; reading
// another project's task dependencies during execution is not allowed.
var fatJarTriggersBenchmarkJar: String? = null
gradle.taskGraph.whenReady {
    val graph = this
    val fatJar = allTasks.firstOrNull { it.path == ":main:fatJar" } ?: return@whenReady
    val seen = mutableSetOf<Task>()
    val pending = ArrayDeque<Task>(listOf(fatJar))
    while (pending.isNotEmpty()) {
        val task = pending.removeFirst()
        if (!seen.add(task)) continue
        if (task.path == fatJarWithBenchmark.get().path || task.path == benchmarkJarRebuild.get().path) {
            fatJarTriggersBenchmarkJar = task.path
        }
        pending.addAll(graph.getDependencies(task))
    }
}

// Starts the runner's --help only; it forks no worker and writes no result document.
val checkBenchmarkJar = tasks.register("checkBenchmarkJar") {
    group = "verification"
    description = "Checks the benchmark jar: --help starts, two builds are identical, the fat jar stays free of it."
    timeout = Duration.ofMinutes(5)
    inputs.files(fatJarWithBenchmark).withPropertyName("benchmarkJar")
    inputs.files(benchmarkJarRebuild).withPropertyName("benchmarkJarRebuild")
    inputs.files(mainFatJar.map { it.archiveFile }).withPropertyName("fatJar")
    doLast {
        val jar = fatJarWithBenchmark.get().archiveFile.get().asFile
        val rebuilt = benchmarkJarRebuild.get().archiveFile.get().asFile
        if (!jar.readBytes().contentEquals(rebuilt.readBytes())) {
            throw GradleException("two builds of ${jar.name} differ")
        }
        val fatJar = mainFatJar.get()
        val fatJarFile = fatJar.archiveFile.get().asFile
        JarFile(fatJarFile).use { zip ->
            val leaked = zip.entries().asSequence().map { it.name }
                .firstOrNull { it.startsWith("io/github/semyonsinchenko/ladybug4j/benchmark/") }
            if (leaked != null) {
                throw GradleException("${fatJarFile.name} contains the benchmark class $leaked")
            }
            val mainClass = zip.manifest.mainAttributes.getValue("Main-Class")
            if (mainClass != "io.github.semyonsinchenko.ladybug4j.main.Launcher") {
                throw GradleException("${fatJarFile.name} Main-Class is $mainClass, not the launcher")
            }
        }
        fatJarTriggersBenchmarkJar?.let { throw GradleException(":main:fatJar depends on $it") }
        val help = providers.javaexec {
            executable = benchmarkJarLauncher.get().executablePath.asFile.absolutePath
            classpath(jar)
            jvmArgs("--add-modules", "jdk.incubator.vector", "-Xmx256m")
            args("--help")
            isIgnoreExitValue = true
        }
        val exit = help.result.get().exitValue
        val firstLine = help.standardOutput.asText.get().lineSequence().firstOrNull()
        if (exit != 0 || firstLine?.startsWith("Usage: ladybug4j-bench") != true) {
            throw GradleException(
                "java -jar ${jar.name} --help exited $exit with first line '$firstLine'\n" +
                    help.standardError.asText.get()
            )
        }
        logger.lifecycle("checkBenchmarkJar: ${jar.name} starts, rebuilds identically, and stays out of ${fatJarFile.name}")
    }
}

tasks.named("check") { dependsOn(checkBenchmarkJar) }

val nativeWorktree = layout.projectDirectory.file("../.build-cache/src-v0.22.1")
// build_native.py prefers the checksum-pinned release and publishes either it
// or the pinned-source fallback at one canonical path.
val nativeBinary = layout.projectDirectory.file("../.build-cache/native/cli/lbug")
val nativeMetadata = layout.projectDirectory.file("../.build-cache/native/metadata.json")

tasks.register<Exec>("fetchLadybug") {
    group = "fixtures"
    description = "Ensures the pinned ladybug v0.22.1 source worktree in the build cache."
    commandLine(
        "python3",
        "harness/fixtures/fetch_ladybug.py",
        "--checkout",
        layout.projectDirectory.dir("../ladybug").asFile.path,
    )
}

tasks.register<Exec>("buildNative") {
    group = "fixtures"
    description = "Builds and version-verifies the native lbug shell binary."
    commandLine(
        "timeout", "3600",
        "python3",
        "harness/fixtures/build_native.py",
        "--src", nativeWorktree.asFile.path,
        "--jobs", "8",
    )
}

tasks.register<Exec>("generateFixtures") {
    group = "fixtures"
    description = "Regenerates the small deterministic native fixtures and their manifest."
    dependsOn("buildNative")
    commandLine(
        "timeout", "300",
        "python3",
        "harness/fixtures/generate_fixtures.py",
        "--binary", nativeBinary.asFile.path,
        "--binary-metadata", nativeMetadata.asFile.path,
        "--check-determinism",
    )
}

tasks.register<Exec>("compatibilityFixtures") {
    group = "verification"
    description = "Verifies committed fixture bytes against fixtures/data/manifest.json."
    commandLine("timeout", "60", "python3", "../tools/offline_check.py", "harness/verify_fixtures.py")
}

tasks.register<Exec>("differentialTest") {
    group = "verification"
    description = "Runs the recorded oracle scripts against the native fixture database."
    dependsOn("buildNative")
    commandLine(
        "timeout", "600",
        "python3",
        "harness/run_oracle.py",
        "harness/fixtures/oracle/small_db.jsonl",
        "--binary", nativeBinary.asFile.path,
    )
}
