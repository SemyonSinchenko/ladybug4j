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
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    testImplementation(testFixtures(project(":processor")))
    testImplementation(testFixtures(project(":codegen")))
}

application {
    applicationName = "ladybug4j"
    mainClass = "io.github.semyonsinchenko.ladybug4j.main.Launcher"
    applicationDefaultJvmArgs = listOf("--add-modules", "jdk.incubator.vector")
}

val writeSupportMatrix = tasks.register<JavaExec>("writeSupportMatrix") {
    group = "build"
    description = "Writes the committed deterministic support matrix (support-matrix.json at the repo root)."
    classpath(sourceSets.named("main").get().runtimeClasspath)
    mainClass = "io.github.semyonsinchenko.ladybug4j.main.SupportMatrix"
    args(layout.projectDirectory.file("../support-matrix.json").asFile.absolutePath)
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(10)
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
}
