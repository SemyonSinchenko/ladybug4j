plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    implementation(project(":common"))
    implementation(project(":function"))
    implementation(project(":expression"))
    implementation(project(":processor"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    testImplementation(testFixtures(project(":processor")))
    "jmhImplementation"(testFixtures(project(":processor")))
}

// CodegenCoveragePinTest lists the hand-written main sources of every Java subproject that reference
// the Vector API; generated source directories under a build directory and the third-party :regex
// sources are excluded.
val scannedSourceRoots = provider {
    rootProject.subprojects
        .filter { it.pluginManager.hasPlugin("java") && it.path != ":regex" }
        .flatMap { subproject ->
            val buildDir = subproject.layout.buildDirectory.get().asFile
            subproject.extensions.getByType<SourceSetContainer>().getByName("main").java.srcDirs
                .filter { it.isDirectory && !it.startsWith(buildDir) }
        }
}

tasks.named<Test>("test") {
    inputs.files(scannedSourceRoots)
        .withPropertyName("scannedSourceRoots")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dladybug4j.scanSourceRoots=" + scannedSourceRoots.get().joinToString(File.pathSeparator))
    })
    systemProperty("ladybug4j.rootDir", rootDir.absolutePath)
}
