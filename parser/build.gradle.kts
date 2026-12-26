import java.security.MessageDigest
import java.time.Duration

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
    antlr
}

dependencies {
    implementation(project(":common"))
    antlr(libs.antlr4)
    implementation(libs.antlr4.runtime)
}

// The antlr plugin makes `api` extend `antlr`, which leaks the whole ANTLR tool (ST4, the
// ANTLR 3 runtime, ICU4J, treelayout) onto every consumer's runtime classpath. Generation
// resolves the `antlr` configuration directly; at runtime only antlr4-runtime is needed.
configurations.named("api") {
    setExtendsFrom(extendsFrom.filterNot { it.name == "antlr" })
}

sourceSets.named("main") {
    antlr {
        // Same directory layout as the upstream native tree.
        setSrcDirs(listOf("src/antlr4"))
    }
}

val antlrArguments = listOf("-package", "io.github.semyonsinchenko.ladybug4j.parser.antlr", "-no-listener", "-visitor")

tasks.withType<org.gradle.api.plugins.antlr.AntlrTask>().configureEach {
    arguments = antlrArguments
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(5)
    // The benchmark AST test reads the checksummed workload queries from the root project.
    systemProperty("ladybug4j.rootDir", rootDir.absolutePath)
    systemProperty("ladybug4j.updateGoldens", System.getProperty("ladybug4j.updateGoldens", "false"))
    inputs.dir(rootProject.layout.projectDirectory.dir("benchmark/harness/workload/queries"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/parser"))
}

// Design D8: the ANTLR tool runs twice into separate directories; the outputs must be
// byte-identical, and their normalized hash must equal the committed record that
// tools/generate-build-manifest.py copies into build-manifest.json.
val generationRecord = layout.projectDirectory.file("provenance/generated-sources.json")
val grammarFile = layout.projectDirectory.file("src/antlr4/Cypher.g4")
val antlrToolClasspath = configurations.named("antlr")

fun runAntlr(outputDir: File) {
    outputDir.deleteRecursively()
    outputDir.mkdirs()
    val result = providers.javaexec {
        classpath(antlrToolClasspath)
        mainClass.set("org.antlr.v4.Tool")
        args(antlrArguments + listOf("-o", outputDir.absolutePath, "-Xexact-output-dir", grammarFile.asFile.absolutePath))
        isIgnoreExitValue = true
    }.result.get()
    if (result.exitValue != 0) {
        throw GradleException("ANTLR generation failed with exit code ${result.exitValue}")
    }
}

fun generatedFiles(root: File): Map<String, ByteArray> =
    root.walkTopDown()
        .filter { it.isFile }
        .associate { it.relativeTo(root).invariantSeparatorsPath to it.readBytes() }
        .toSortedMap()

// ANTLR embeds the absolute grammar path in the first line of each Java file.
fun normalizedHash(files: Map<String, ByteArray>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val header = Regex("^// Generated from .*? by ANTLR ([0-9.]+)$", RegexOption.MULTILINE)
    for ((path, bytes) in files) {
        val text = String(bytes, Charsets.UTF_8).replaceFirst(header, "// Generated from Cypher.g4 by ANTLR $1")
        digest.update(path.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(text.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun generateTwiceAndHash(): Pair<String, Int> {
    val scratch = layout.buildDirectory.dir("parser-generation-check").get().asFile
    val first = generatedFiles(File(scratch, "first").also(::runAntlr))
    val second = generatedFiles(File(scratch, "second").also(::runAntlr))
    if (first.keys != second.keys) {
        throw GradleException("ANTLR generation is not reproducible: file sets differ ${first.keys} vs ${second.keys}")
    }
    val different = first.keys.filterNot { first.getValue(it).contentEquals(second.getValue(it)) }
    if (different.isNotEmpty()) {
        throw GradleException("ANTLR generation is not reproducible: $different differ between runs")
    }
    return normalizedHash(first) to first.size
}

fun generationRecordJson(hash: String, fileCount: Int): String =
    """
    {
      "generator": "./gradlew :parser:recordParserGeneration",
      "antlr": "${libs.versions.antlr4.get()}",
      "arguments": [${antlrArguments.joinToString(", ") { "\"$it\"" }}],
      "normalization": "first '// Generated from <path> by ANTLR <version>' line rewritten to '// Generated from Cypher.g4 by ANTLR <version>'",
      "files": $fileCount,
      "sha256": "$hash"
    }
    """.trimIndent() + "\n"

tasks.register("checkParserGeneration") {
    group = "verification"
    description = "Generates the parser twice, requires byte-identical output, and checks the committed hash."
    inputs.file(grammarFile)
    inputs.file(generationRecord)
    doLast {
        val (hash, fileCount) = generateTwiceAndHash()
        val expected = generationRecordJson(hash, fileCount)
        val recorded = generationRecord.asFile.takeIf { it.isFile }?.readText()
        if (recorded != expected) {
            throw GradleException(
                "parser/provenance/generated-sources.json is stale (generated sha256 $hash, $fileCount files); " +
                    "run ./gradlew :parser:recordParserGeneration and regenerate build-manifest.json",
            )
        }
        logger.lifecycle("parser generation reproducible: $fileCount files, sha256 $hash")
    }
}

tasks.register("recordParserGeneration") {
    group = "build"
    description = "Writes the normalized generated-parser hash record (parser/provenance/generated-sources.json)."
    doLast {
        val (hash, fileCount) = generateTwiceAndHash()
        generationRecord.asFile.writeText(generationRecordJson(hash, fileCount))
        logger.lifecycle("wrote ${generationRecord.asFile} ($fileCount files, sha256 $hash)")
    }
}

tasks.named("check") {
    dependsOn("checkParserGeneration")
}
