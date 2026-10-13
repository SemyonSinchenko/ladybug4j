plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.incubator-vector")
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
