import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    `java-test-fixtures`
}

dependencies {
    api(project(":common"))
    implementation(project(":regex"))
    testImplementation(testFixtures(project(":common")))
    testFixturesImplementation(project(":common"))
    testImplementation(libs.arrow.memory.core)
    testImplementation(libs.arrow.memory.unsafe)
}

// The definition bodies are extracted at build time by a JDK-only tool, so the committed
// *Definitions sources stay the single source of every operation.
val kernelTool: SourceSet = sourceSets.create("kernelTool")

val kernelDefinitions =
    layout.projectDirectory.dir(
        "src/main/java/io/github/semyonsinchenko/ladybug4j/function/kernel"
    )
val generatedKernelBodies =
    layout.buildDirectory.dir("generated/sources/kernelBodies/java/main")

sourceSets["main"].java.srcDir(generatedKernelBodies)

val kernelBodyClasspath = kernelTool.runtimeClasspath

fun JavaExec.kernelBodyExtraction(output: Provider<Directory>) {
    group = "build"
    description = "Extracts and checks the kernel definition bodies"
    classpath = kernelBodyClasspath
    mainClass.set(
        "io.github.semyonsinchenko.ladybug4j.function.kernel.tool.KernelBodyExtractor"
    )
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(kernelDefinitions.asFile.absolutePath, output.get().asFile.absolutePath)
    })
    inputs.files(fileTree(kernelDefinitions) { include("*Definitions.java") })
        .withPropertyName("kernelDefinitions")
    outputs.dir(output)
}

val generateKernelBodies =
    tasks.register<JavaExec>("generateKernelBodies") {
        kernelBodyExtraction(generatedKernelBodies)
    }

tasks.named<JavaCompile>("compileJava") {
    dependsOn(generateKernelBodies)
}

// Regeneration must be byte-identical: extract twice into separate directories and compare.
val kernelBodiesCheckA =
    tasks.register<JavaExec>("extractKernelBodiesCheckA") {
        kernelBodyExtraction(layout.buildDirectory.dir("kernelBodiesCheck/a"))
    }
val kernelBodiesCheckB =
    tasks.register<JavaExec>("extractKernelBodiesCheckB") {
        kernelBodyExtraction(layout.buildDirectory.dir("kernelBodiesCheck/b"))
    }

tasks.register("checkKernelBodies") {
    group = "verification"
    description = "Generates the kernel bodies twice and requires byte-identical output"
    dependsOn(kernelBodiesCheckA, kernelBodiesCheckB)
    doLast {
        val a = layout.buildDirectory.dir("kernelBodiesCheck/a").get().asFile
        val b = layout.buildDirectory.dir("kernelBodiesCheck/b").get().asFile
        val filesA =
            a.walkTopDown().filter { it.isFile }.map { it.relativeTo(a).path }.toList().sorted()
        val filesB =
            b.walkTopDown().filter { it.isFile }.map { it.relativeTo(b).path }.toList().sorted()
        if (filesA != filesB) {
            throw GradleException(
                "kernel body extraction is not reproducible: file lists differ ($filesA vs $filesB)"
            )
        }
        for (path in filesA) {
            if (!a.resolve(path).readBytes().contentEquals(b.resolve(path).readBytes())) {
                throw GradleException(
                    "kernel body extraction is not reproducible: $path differs between runs"
                )
            }
        }
        logger.lifecycle("kernel body extraction reproducible: ${filesA.size} file(s)")
        a.deleteRecursively()
        b.deleteRecursively()
    }
}

tasks.named("check") {
    dependsOn("checkKernelBodies")
}

// Tests check the extractor itself and the generated bodies.
sourceSets["test"].compileClasspath += kernelTool.output
sourceSets["test"].runtimeClasspath += kernelTool.output
tasks.named<Test>("test") {
    classpath += kernelTool.output
    // The kernel and hash tests read native fixtures from the root project.
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/expression"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/string-kernels"))
    inputs.file(
        rootProject.layout.projectDirectory.file(
            "fixtures/native-v49/pipeline/pipeline-fixture-manifest.json"
        )
    )
}
