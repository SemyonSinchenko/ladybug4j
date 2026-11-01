import java.time.Duration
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
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(5)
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
    description = "Compares results on the LDBC SF0.1 database with the recorded native results: -Pdb=<path> [-Pthreads=<n,...>]."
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
    }
}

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
