import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
}

dependencies {
    implementation(project(":common"))
    implementation(project(":function"))
    testImplementation(testFixtures(project(":common")))
    testImplementation(testFixtures(project(":function")))
    "jmhImplementation"(testFixtures(project(":common")))
}

// The interpreter's batch kernels are generated at build time from the kernel definitions.
val kernelGen: SourceSet = sourceSets.create("kernelGen")

dependencies {
    "kernelGenImplementation"(project(":common"))
    "kernelGenImplementation"(project(":function"))
}

val generatedInterpreterKernels =
    layout.buildDirectory.dir("generated/sources/kernels/java/main")
sourceSets["main"].java.srcDir(generatedInterpreterKernels)

val kernelGenClasspath = kernelGen.runtimeClasspath

fun JavaExec.interpreterKernelGeneration(output: Provider<Directory>) {
    group = "build"
    description = "Generates the interpreter's batch kernels from the kernel definitions"
    classpath = kernelGenClasspath
    mainClass.set(
        "io.github.semyonsinchenko.ladybug4j.expression.InterpreterKernelGenerator"
    )
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(output.get().asFile.absolutePath)
    })
    inputs.files(kernelGenClasspath).withPropertyName("generatorClasspath")
    outputs.dir(output)
}

val generateInterpreterKernels =
    tasks.register<JavaExec>("generateInterpreterKernels") {
        interpreterKernelGeneration(generatedInterpreterKernels)
    }

tasks.named<JavaCompile>("compileJava") {
    dependsOn(generateInterpreterKernels)
}

val interpreterKernelsCheckA =
    tasks.register<JavaExec>("generateInterpreterKernelsCheckA") {
        interpreterKernelGeneration(layout.buildDirectory.dir("interpreterKernelsCheck/a"))
    }
val interpreterKernelsCheckB =
    tasks.register<JavaExec>("generateInterpreterKernelsCheckB") {
        interpreterKernelGeneration(layout.buildDirectory.dir("interpreterKernelsCheck/b"))
    }

tasks.register("checkInterpreterKernels") {
    group = "verification"
    description = "Generates the interpreter kernels twice and requires byte-identical output"
    dependsOn(interpreterKernelsCheckA, interpreterKernelsCheckB)
    doLast {
        val a = layout.buildDirectory.dir("interpreterKernelsCheck/a").get().asFile
        val b = layout.buildDirectory.dir("interpreterKernelsCheck/b").get().asFile
        val filesA =
            a.walkTopDown().filter { it.isFile }.map { it.relativeTo(a).path }.toList().sorted()
        val filesB =
            b.walkTopDown().filter { it.isFile }.map { it.relativeTo(b).path }.toList().sorted()
        if (filesA != filesB) {
            throw GradleException(
                "interpreter kernel generation is not reproducible: file lists differ"
            )
        }
        for (path in filesA) {
            if (!a.resolve(path).readBytes().contentEquals(b.resolve(path).readBytes())) {
                throw GradleException(
                    "interpreter kernel generation is not reproducible: $path differs"
                )
            }
        }
        logger.lifecycle("interpreter kernel generation reproducible: ${filesA.size} file(s)")
        a.deleteRecursively()
        b.deleteRecursively()
    }
}

tasks.named("check") {
    dependsOn("checkInterpreterKernels")
}

// Every test JVM of this module runs the interpreter's vector arithmetic flavor whatever the host's
// species width, so its differential and allocation tests cover it on any CPU.
tasks.withType<Test>().configureEach {
    systemProperty("ladybug4j.forceVectorArithmetic", "true")
}

tasks.named<Test>("test") {
    // The kernel tests read the native expression fixtures from the root project.
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/expression"))
    // InterpreterKernelSourceTest scans every module's sources for committed generated kernels, so a
    // source change in any module must rerun it.
    inputs.files(
        rootProject.subprojects.map { module ->
            module.fileTree(module.layout.projectDirectory.dir("src")) { include("**/*.java") }
        },
    ).withPropertyName("allModuleSources")
}
