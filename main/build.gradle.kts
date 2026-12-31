import java.time.Duration
import java.util.zip.ZipFile
import java.util.jar.Manifest

plugins {
    id("ladybug4j.jvm")
    id("ladybug4j.publish")
    id("ladybug4j.incubator-vector")
    id("ladybug4j.jmh")
    application
}

dependencies {
    implementation(project(":common"))
    implementation(project(":parser"))
    api(project(":binder"))
    implementation(project(":catalog"))
    api(project(":function"))
    implementation(project(":planner"))
    api(project(":optimizer"))
    api(project(":storage"))
    implementation(project(":expression"))
    api(project(":processor"))
    implementation(project(":graph"))
    implementation(project(":codegen"))
    implementation(project(":tools"))
    // Plugins: main reads only their support catalogs, and neither the runtime classpath nor the
    // distributable jar carries them. The support matrix and the tests see them.
    compileOnly(project(":s3"))
    testImplementation(project(":s3"))
    compileOnly(project(":webhdfs"))
    testImplementation(project(":webhdfs"))
    // Arrow Java imports the C Data export in tests that cross-check it; never a runtime dependency.
    testImplementation(libs.arrow.c.data)
    testImplementation(libs.arrow.vector)
    testImplementation(libs.arrow.memory.core)
    testRuntimeOnly(libs.arrow.memory.unsafe)
    testRuntimeOnly(libs.slf4j.jdk14)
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
            "--enable-native-access=ALL-UNNAMED")
}

val writeSupportMatrix = tasks.register<JavaExec>("writeSupportMatrix") {
    group = "build"
    description = "Writes the committed deterministic support matrix (support-matrix.json at the repo root)."
    classpath(sourceSets.named("main").get().runtimeClasspath)
    classpath(project(":s3").tasks.named("jar"))
    classpath(project(":webhdfs").tasks.named("jar"))
    mainClass = "io.github.semyonsinchenko.ladybug4j.main.SupportMatrix"
    args(layout.projectDirectory.file("../support-matrix.json").asFile.absolutePath)
}

tasks.register<JavaExec>("writeStageSeed") {
    group = "build"
    description = "Writes the committed stage seed from the training workload (StageSeedGenerator)."
    classpath(sourceSets.named("test").get().runtimeClasspath)
    mainClass = "io.github.semyonsinchenko.ladybug4j.main.StageSeedGenerator"
    workingDir = layout.projectDirectory.asFile
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}

// NativeProcessGateTest scans the compiled main, test, test-fixture, and smoke classes of every Java
// subproject. Resolved lazily so every project is configured; only source sets with Java
// sources are listed, so a listed directory that is missing at test time is a real gap.
val scannedSourceSets = setOf("main", "test", "testFixtures", "smoke")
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
// generated source directories under a build directory, the third-party :regex and the Spring Boot
// :server distribution (compiled against Spring, which this test classpath does not carry) are
// excluded.
val scannedSourceRoots = provider {
    rootProject.subprojects
        .filter { it.pluginManager.hasPlugin("java") && it.path != ":regex" && it.path != ":server" }
        .flatMap { subproject ->
            val buildDir = subproject.layout.buildDirectory.get().asFile
            subproject.extensions.getByType<SourceSetContainer>().getByName("main").java.srcDirs
                .filter { it.isDirectory && !it.startsWith(buildDir) }
        }
}

tasks.named<Test>("test") {
    timeout = Duration.ofMinutes(15)
    // Two test JVMs split the classes; slow suites run in slowTest, allocation budgets serially.
    maxParallelForks = 2
    // Arrow Java, the tests' cross-check consumer, wraps C structs as direct buffers; native access
    // comes from the JVM plugin.
    jvmArgs("--add-opens=java.base/java.nio=ALL-UNNAMED")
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
    // The differential tests run a short seeded budget by default; maintainers raise it.
    systemProperty("ladybug4j.differentialSeeds", System.getProperty("ladybug4j.differentialSeeds", "200"))
    inputs.dir(rootProject.layout.projectDirectory.dir("benchmark/harness/workload/queries"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/binder"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/catalog"))
    inputs.dir(rootProject.layout.projectDirectory.dir("fixtures/native-v49/planner"))
    // SupportMatrixTest compares the generator output with the committed matrix byte for byte.
    inputs.file(rootProject.layout.projectDirectory.file("support-matrix.json"))
    inputs.file(rootProject.layout.projectDirectory.file("docs/not-for-humans/architecture-map.md"))
}

// runtime-dependencies.json at the repository root is the reviewed list of every external
// artifact allowed on this runtime classpath; the allowlist check, the fat jar's license
// packing, and the build manifest all read it. Platform components such as jackson-bom
// contribute no artifact and are not listed.
val runtimeDependenciesFile = rootProject.layout.projectDirectory.file("runtime-dependencies.json").asFile
val runtimeArtifacts = configurations.named("runtimeClasspath").map { it.incoming.artifacts }

data class RuntimeArtifact(val module: String, val version: String, val file: File)

fun resolvedRuntimeArtifacts(): List<RuntimeArtifact> =
    runtimeArtifacts.get().artifacts.mapNotNull { artifact ->
        val id = artifact.id.componentIdentifier
        if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
            RuntimeArtifact("${id.group}:${id.module}", id.version, artifact.file)
        } else {
            null
        }
    }

@Suppress("UNCHECKED_CAST")
fun runtimeAllowlist(): Map<String, Any?> =
    groovy.json.JsonSlurper().parse(runtimeDependenciesFile) as Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun allowlistEntries(): List<Map<String, Any?>> = runtimeAllowlist()["artifacts"] as List<Map<String, Any?>>

tasks.register("checkRuntimeDependencies") {
    group = "verification"
    description = "Fails when the resolved runtime artifacts differ from runtime-dependencies.json."
    inputs.file(runtimeDependenciesFile)
    inputs.files(configurations.named("runtimeClasspath")).withPropertyName("runtimeClasspath")
    doLast {
        val resolved = resolvedRuntimeArtifacts().associateBy { it.module }
        val entries = allowlistEntries()
        val offenders = mutableListOf<String>()
        val modules = entries.map { it["module"] as String? ?: "" }
        if (modules != modules.sorted()) {
            offenders += "entries are not sorted by module"
        }
        val listed = mutableSetOf<String>()
        for (entry in entries) {
            val module = entry["module"] as String? ?: ""
            val version = entry["version"] as String? ?: ""
            if (!listed.add(module)) {
                offenders += "$module is listed twice"
            }
            if ((entry["reason"] as String?).isNullOrBlank()) {
                offenders += "$module has no reason"
            }
            if ((entry["license"] as String?).isNullOrBlank()) {
                offenders += "$module has no license"
            }
            val source = entry["license-source"] as String?
            if (source.isNullOrBlank()) {
                offenders += "$module has no license source"
            } else if (source != "jar" && !(source.startsWith("licenses/") && rootProject.file(source).isFile)) {
                offenders += "$module license source $source is neither `jar` nor a file under licenses/"
            }
            val actual = resolved[module]?.version
            if (actual == null) {
                offenders += "$module:$version is allowlisted but no longer on the runtime classpath"
            } else if (actual != version) {
                offenders += "$module resolves to $actual but the allowlist pins $version"
            }
        }
        for (artifact in resolved.values) {
            if (artifact.module !in listed) {
                offenders += "${artifact.module}:${artifact.version} is on the runtime classpath but not allowlisted"
            }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "runtime dependency allowlist violations (runtime-dependencies.json):\n  " +
                    offenders.joinToString("\n  ")
            )
        }
        logger.lifecycle("checked ${resolved.size} runtime artifacts against runtime-dependencies.json")
    }
}

// The self-contained distributable jar. Every input keeps its paths;
// nothing is minimized, shaded, or relocated. Shared metadata is merged by mergeJarMetadata and
// every other duplicate path fails the build.
// The one published source of the required JVM options; see RequiredJvmOptions.
val jvmOptionsResource = "io/github/semyonsinchenko/ladybug4j/main/jvm-options"
val jvmOptionsFile = layout.projectDirectory.file("src/main/resources/$jvmOptionsResource")
// The published client limits, read by launchers before a JVM starts.
val clientLimitsResource = "io/github/semyonsinchenko/ladybug4j/main/client-limits"
val clientLimitsFile = layout.projectDirectory.file("src/main/resources/$clientLimitsResource")

// The manifest attributes of the options a manifest can carry, from the options text.
fun manifestOptions(text: String = jvmOptionsFile.asFile.readText()): Map<String, String> {
    val options = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    fun value(prefix: String): String =
        options.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
            ?: throw GradleException("$jvmOptionsResource lists no option starting with $prefix")
    return mapOf("Enable-Native-Access" to value("--enable-native-access="))
}

val fatJarExcludes = listOf(
    "module-info.class",
    "META-INF/versions/*/module-info.class",
    "META-INF/*.SF",
    "META-INF/*.DSA",
    "META-INF/*.RSA",
    "META-INF/*.EC",
    "META-INF/MANIFEST.MF",
    "META-INF/INDEX.LIST",
    // Maven's generated per-artifact listing of transitive dependencies. It names artifacts this
    // jar does not bundle; runtime-dependencies.json and THIRD_PARTY_NOTICES.md record what is
    // bundled and under which license.
    "META-INF/DEPENDENCIES",
) + io.github.semyonsinchenko.buildlogic.JarMetadataMerger.MERGED_PATTERNS

val mergedMetadataDir = layout.buildDirectory.dir("merged-metadata")
val mainResourcesDir = sourceSets.named("main").map { it.output.resourcesDir!! }

val mergeJarMetadata = tasks.register("mergeJarMetadata") {
    group = "build"
    description = "Merges service files, license texts, and notices of the fat jar's inputs."
    dependsOn(tasks.named("processResources"))
    inputs.file(runtimeDependenciesFile)
    inputs.files(configurations.named("runtimeClasspath")).withPropertyName("runtimeClasspath")
    inputs.files(mainResourcesDir).withPropertyName("mainResources")
    outputs.dir(mergedMetadataDir)
    doLast {
        val entries = allowlistEntries().associateBy { it["module"] as String }
        val inputs = mutableListOf(
            io.github.semyonsinchenko.buildlogic.JarMetadataMerger.Input(project.path, mainResourcesDir.get(), null, emptyMap(), false)
        )
        for (artifact in runtimeArtifacts.get().artifacts) {
            val id = artifact.id.componentIdentifier
            if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                val module = "${id.group}:${id.module}"
                val entry = entries[module] ?: throw GradleException("$module is not in runtime-dependencies.json")
                @Suppress("UNCHECKED_CAST")
                inputs += io.github.semyonsinchenko.buildlogic.JarMetadataMerger.Input(
                    module,
                    artifact.file,
                    entry["license"] as String,
                    (entry["license-texts"] as Map<String, String>?) ?: emptyMap(),
                    entry["license-source"] == "jar",
                )
            } else {
                // The regex project's SafeRE jar ships the Unicode license of its character tables.
                val licenseTexts =
                    if (artifact.file.name.startsWith("regex-")) {
                        mapOf("META-INF/LICENSE-Unicode.txt" to "Unicode-3.0")
                    } else {
                        emptyMap()
                    }
                inputs += io.github.semyonsinchenko.buildlogic.JarMetadataMerger.Input(
                    id.displayName, artifact.file, null, licenseTexts, false
                )
            }
        }
        io.github.semyonsinchenko.buildlogic.JarMetadataMerger().merge(inputs, mergedMetadataDir.get().asFile)
    }
}

val fatJar = tasks.register<Jar>("fatJar") {
    group = "build"
    description = "Builds the self-contained distributable jar ladybug4j-<version>-all.jar."
    archiveBaseName = "ladybug4j"
    archiveClassifier = "all"
    dependsOn(configurations.named("runtimeClasspath"))
    // Child-spec excludes over archive trees are not part of the task's fingerprint.
    inputs.property("fatJarExcludes", fatJarExcludes)
    from(sourceSets.named("main").map { it.output }) { exclude(fatJarExcludes) }
    // Resolution order of the locked graph; duplicates fail, so order never picks a winner.
    from(configurations.named("runtimeClasspath").map { classpath -> classpath.files.map { zipTree(it) } }) {
        exclude(fatJarExcludes)
    }
    from(mergeJarMetadata)
    from(rootProject.layout.projectDirectory.files("LICENSE", "LICENSE-APACHE", "LICENSE-WTFPL")) { into("META-INF") }
    from(rootProject.layout.projectDirectory.file("THIRD_PARTY_NOTICES.md")) { into("META-INF") }
    from(rootProject.layout.projectDirectory.dir("licenses")) { into("META-INF/licenses") }
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    inputs.file(jvmOptionsFile)
    manifest {
        attributes(
            "Main-Class" to "io.github.semyonsinchenko.ladybug4j.main.Launcher",
            // Bundled jars may carry versioned classes under META-INF/versions.
            "Multi-Release" to "true",
            // The required JVM option a manifest can carry, from the published options resource;
            // --add-modules cannot be.
            "Enable-Native-Access" to manifestOptions().getValue("Enable-Native-Access"),
            "Implementation-Version" to project.version.toString(),
        )
    }
}

// Reads the published required-options resource and the manifest from the built jar, without a
// JVM launch, and fails unless the manifest names exactly the resource's manifest options.
val checkJvmOptions = tasks.register("checkJvmOptions") {
    group = "verification"
    description = "Checks the fat jar's jvm-options resource against its manifest, and its client-limits resource."
    inputs.files(fatJar).withPropertyName("fatJar")
    inputs.file(jvmOptionsFile)
    inputs.file(clientLimitsFile)
    doLast {
        val jar = fatJar.get().archiveFile.get().asFile
        ZipFile(jar).use { zip ->
            val entry = zip.getEntry(jvmOptionsResource)
                ?: throw GradleException("${jar.name} has no $jvmOptionsResource resource")
            val packed = zip.getInputStream(entry).readBytes().toString(Charsets.UTF_8)
            if (packed != jvmOptionsFile.asFile.readText()) {
                throw GradleException("${jar.name} packs a $jvmOptionsResource that differs from the source")
            }
            val manifest = Manifest(zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")))
            val expected = manifestOptions(packed)
            for ((name, value) in expected) {
                val actual = manifest.mainAttributes.getValue(name)
                if (actual != value) {
                    throw GradleException("${jar.name} manifest $name is '$actual', the options resource says '$value'")
                }
            }
            val listed = packed.lines().filter { it.isNotBlank() }
            if (listed.size != 2 || listed.none { it.startsWith("--add-modules=") }) {
                throw GradleException("$jvmOptionsResource must list the vector module and native access")
            }
            val limits = zip.getEntry(clientLimitsResource)
                ?: throw GradleException("${jar.name} has no $clientLimitsResource resource")
            if (zip.getInputStream(limits).readBytes().toString(Charsets.UTF_8) != clientLimitsFile.asFile.readText()) {
                throw GradleException("${jar.name} packs a $clientLimitsResource that differs from the source")
            }
        }
    }
}
tasks.named("check") { dependsOn(checkJvmOptions) }

val checkFatJarSize = tasks.register("checkFatJarSize") {
    group = "verification"
    description = "Fails when the fat jar or its own code exceeds its budget in runtime-dependencies.json."
    inputs.file(runtimeDependenciesFile)
    inputs.files(fatJar).withPropertyName("fatJar")
    doLast {
        val jar = fatJar.get().archiveFile.get().asFile
        val size = jar.length()
        val budget = (runtimeAllowlist()["fat-jar-budget-bytes"] as Number).toLong()
        if (size > budget) {
            val largest = resolvedRuntimeArtifacts().sortedByDescending { it.file.length() }.take(5)
                .joinToString("\n  ") { "${it.module}:${it.version} ${it.file.length()} bytes" }
            throw GradleException(
                "${jar.name} is $size bytes, over the budget of $budget bytes in runtime-dependencies.json; " +
                    "largest bundled artifacts:\n  $largest"
            )
        }
        logger.lifecycle("${jar.name}: $size bytes, budget $budget bytes")
        // Own code: the compressed bytes of the project's own classes and resources, so type
        // breadth shows apart from dependency updates.
        val ownBudget = (runtimeAllowlist()["own-code-budget-bytes"] as Number).toLong()
        val ownSizes = mutableMapOf<String, Long>()
        ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                if (entry.name.startsWith("io/github/semyonsinchenko/ladybug4j/")) {
                    val module = entry.name.split('/').getOrElse(4) { "" }
                    ownSizes.merge(module, entry.compressedSize, Long::plus)
                }
            }
        }
        val own = ownSizes.values.sum()
        if (own > ownBudget) {
            val largest = ownSizes.entries.sortedByDescending { it.value }.take(5)
                .joinToString("\n  ") { "${it.key} ${it.value} bytes" }
            throw GradleException(
                "${jar.name} carries $own bytes of own code, over the budget of $ownBudget bytes in " +
                    "runtime-dependencies.json; largest packages:\n  $largest"
            )
        }
        logger.lifecycle("${jar.name}: $own bytes of own code, budget $ownBudget bytes")
    }
}

tasks.named("check") { dependsOn(checkFatJarSize) }

// The smoke driver compiles against the fat jar alone, so it can use
// nothing the jar does not carry.
val smoke = sourceSets.create("smoke") {
    compileClasspath = files(fatJar)
    runtimeClasspath = output + files(fatJar)
}

val smokeFixture = rootProject.layout.projectDirectory.file("fixtures/native-v49/optimizer/benchmark-small-db")
val committedSupportMatrix = rootProject.layout.projectDirectory.file("support-matrix.json")
// The support areas of the byte-source plugins: main reads their catalogs statically, the fat jar
// does not carry them.
val pluginAreas = listOf("s3", "webhdfs")
val smokeLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
val smokeJvmBounds = listOf("-Xmx256m", "-XX:+ExitOnOutOfMemoryError")
val smokeWatchdogSeconds = 120

// Runs the pinned JDK's `java` on the fat jar; not a native oracle binary. A single-jar class
// path without a main class makes Gradle launch it as `java -jar`.
val fatJarSmoke = tasks.register("fatJarSmoke") {
    group = "verification"
    description = "Starts separate JVMs on the fat jar alone: launcher output, startup validation, and a query."
    timeout = Duration.ofMinutes(5)
    dependsOn(fatJar, smoke.classesTaskName)
    inputs.files(fatJar).withPropertyName("fatJar")
    inputs.files(smoke.output).withPropertyName("smokeClasses")
    inputs.file(smokeFixture).withPropertyName("fixture")
    inputs.file(committedSupportMatrix)
    doLast {
        val jar = fatJar.get().archiveFile.get().asFile
        val java = smokeLauncher.get().executablePath.asFile.absolutePath

        fun step(name: String, configure: JavaExecSpec.() -> Unit): ExecOutput {
            logger.lifecycle("fatJarSmoke step $name")
            val output = providers.javaexec {
                executable = java
                jvmArgs(smokeJvmBounds)
                isIgnoreExitValue = true
                configure()
            }
            output.result.get()
            return output
        }

        fun failure(name: String, output: ExecOutput, problem: String): GradleException =
            GradleException(
                "fatJarSmoke step $name: $problem (exit ${output.result.get().exitValue})\n" +
                    "stdout:\n${output.standardOutput.asText.get()}\nstderr:\n${output.standardError.asText.get()}"
            )

        val version = "1 (-jar --version)"
        val versionRun = step(version) {
            classpath(jar)
            jvmArgs("--add-modules", "jdk.incubator.vector")
            args("--version")
        }
        val firstLine = versionRun.standardOutput.asText.get().lineSequence().firstOrNull()
        if (versionRun.result.get().exitValue != 0 || firstLine != "ladybug4j ${project.version}") {
            throw failure(version, versionRun, "expected exit 0 and first line `ladybug4j ${project.version}`")
        }

        val matrix = "2 (-jar --support-matrix)"
        val matrixRun = step(matrix) {
            classpath(jar)
            jvmArgs("--add-modules", "jdk.incubator.vector")
            args("--support-matrix")
        }
        // The committed matrix lists the byte-source plugins too; the fat jar does not carry them,
        // so their support entries (never the first) are left out of the expected output.
        val pluginEntry = Regex(""",\n    \{\n      "area": "(${pluginAreas.joinToString("|")})",.*?\n    }""", RegexOption.DOT_MATCHES_ALL)
        val expectedMatrix = committedSupportMatrix.asFile.readText().replace(pluginEntry, "")
        if (matrixRun.result.get().exitValue != 0 ||
            matrixRun.standardOutput.asText.get() != expectedMatrix
        ) {
            throw failure(matrix, matrixRun, "expected exit 0 and the committed support-matrix.json without the plugin entries")
        }

        // The Vector API module is optional: a plain -jar launch passes startup validation.
        val noVector = "3 (-jar without --add-modules)"
        val noVectorRun = step(noVector) {
            classpath(jar)
            args("--version")
        }
        if (noVectorRun.result.get().exitValue != 0 ||
            noVectorRun.standardOutput.asText.get().lineSequence().firstOrNull() != "ladybug4j ${project.version}"
        ) {
            throw failure(noVector, noVectorRun, "expected exit 0 without the Vector API module")
        }

        // Manifest attributes apply only to -jar launches, so a class-path launch passes every option.
        val query = "4 (FatJarSmoke on the jar plus the smoke classes)"
        val queryRun = step(query) {
            classpath(jar, smoke.output.classesDirs)
            mainClass = "io.github.semyonsinchenko.ladybug4j.main.smoke.FatJarSmoke"
            jvmArgs(
                "--add-modules", "jdk.incubator.vector",
                "--enable-native-access=ALL-UNNAMED",
            )
            args(smokeFixture.asFile.absolutePath, smokeWatchdogSeconds.toString())
        }
        if (queryRun.result.get().exitValue != 0) {
            throw failure(query, queryRun, "the smoke driver failed")
        }
        logger.lifecycle("fatJarSmoke: all four steps passed on ${jar.name}")
    }
}

tasks.named("check") { dependsOn(fatJarSmoke) }

// The per-module jars on the module path: the engine's own jars keep their module-info, and the
// third-party jars become named or automatic modules. The driver runs on the class path, reading
// the exported `api` package and, through --add-exports, the client session.
// The Arrow Java adapter reads the public API's results as Arrow vectors in the smoke.
val moduleSmokeAdapter = configurations.create("moduleSmokeAdapter") {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    moduleSmokeAdapter(project(":arrow"))
}
val moduleSmoke = sourceSets.create("moduleSmoke") {
    compileClasspath = files(tasks.named("jar")) + configurations.named("runtimeClasspath").get() + moduleSmokeAdapter
}

val modulePathSmoke = tasks.register("modulePathSmoke") {
    group = "verification"
    description = "Starts a JVM with the per-module jars on the module path and runs a query through the public API and the client session."
    timeout = Duration.ofMinutes(5)
    // The build excludes two Arrow transitives the adapter never loads (see LadybugJvmPlugin), but
    // arrow-vector's module descriptor requires them, so a module path needs them back.
    val arrowModuleRequirements = configurations.detachedConfiguration(
        dependencies.create(libs.arrow.vector.get()),
    ).filter { it.name.startsWith("commons-codec-") || it.name.startsWith("jackson-datatype-jsr310-") }
    // The engine alone: no Arrow library on it.
    val enginePath = files(tasks.named("jar")) + configurations.named("runtimeClasspath").get()
    val modulePath = enginePath + moduleSmokeAdapter + arrowModuleRequirements
    dependsOn(moduleSmoke.classesTaskName)
    inputs.files(modulePath).withPropertyName("modulePath")
    inputs.files(moduleSmoke.output).withPropertyName("smokeClasses")
    inputs.file(smokeFixture).withPropertyName("fixture")
    doLast {
        val java = smokeLauncher.get().executablePath.asFile.absolutePath
        val optional = listOf("codegen", "tools", "regex")
        // The second launch leaves the optional modules (code generation, the inspectors and the
        // regex engine) off the module path altogether, does not add the Vector API module, and
        // limits the observable modules so that jdk.jfr is not resolved either.
        fun withoutOptional(path: FileCollection) =
            path.filter { jar -> optional.none { jar.name.startsWith("$it-") || jar.name == "$it.jar" } }
        val withoutOptional = withoutOptional(modulePath)
        val answers = mutableMapOf<String, String>()
        for ((mode, path, roots) in listOf(
            Triple("generated", modulePath, "io.github.semyonsinchenko.ladybug4j.main,io.github.semyonsinchenko.ladybug4j.arrow,io.github.semyonsinchenko.ladybug4j.codegen,io.github.semyonsinchenko.ladybug4j.tools,org.safere,jdk.incubator.vector"),
            Triple("interpreted", withoutOptional, "io.github.semyonsinchenko.ladybug4j.main,io.github.semyonsinchenko.ladybug4j.arrow"),
        )) {
            val limit = if (mode == "interpreted") {
                listOf("--limit-modules", "java.se,jdk.unsupported,io.github.semyonsinchenko.ladybug4j.main,io.github.semyonsinchenko.ladybug4j.arrow")
            } else {
                listOf()
            }
            val output = providers.javaexec {
                executable = java
                isIgnoreExitValue = true
                classpath(moduleSmoke.output.classesDirs)
                mainClass = "io.github.semyonsinchenko.ladybug4j.smoke.ModulePathSmoke"
                jvmArgs(smokeJvmBounds)
                jvmArgs(
                    "--module-path", path.asPath,
                    "--add-modules", roots,
                    "--add-exports",
                    "io.github.semyonsinchenko.ladybug4j.main/io.github.semyonsinchenko.ladybug4j.main.client=ALL-UNNAMED",
                    // The engine's modules, and the Arrow Java adapter's own needs.
                    "--enable-native-access=io.github.semyonsinchenko.ladybug4j.common,io.github.semyonsinchenko.ladybug4j.storage,org.apache.arrow.c",
                    "--illegal-native-access=deny",
                    "--add-opens=java.base/java.nio=org.apache.arrow.memory.core",
                )
                jvmArgs(limit)
                args(smokeFixture.asFile.absolutePath, smokeWatchdogSeconds.toString(), mode)
            }
            val exit = output.result.get().exitValue
            if (exit != 0) {
                throw GradleException(
                    "modulePathSmoke ($mode) failed (exit $exit)\n" +
                        "stdout:\n${output.standardOutput.asText.get()}\nstderr:\n${output.standardError.asText.get()}"
                )
            }
            val line = output.standardOutput.asText.get().trim()
            logger.lifecycle("modulePathSmoke ($mode): $line")
            answers[mode] = line.substringAfter("ModulePathSmoke: OK ")
        }
        if (answers["generated"] != answers["interpreted"]) {
            throw GradleException("modulePathSmoke: the two launches disagree: $answers")
        }
        // The launcher on the engine alone (no Arrow library) and without the tools module refuses
        // inspection before opening anything.
        val engineOnly = withoutOptional(enginePath)
        engineOnly.firstOrNull { it.name.startsWith("arrow-") }?.let {
            throw GradleException("modulePathSmoke: the engine's runtime classpath carries ${it.name}")
        }
        val inspect = providers.javaexec {
            executable = java
            isIgnoreExitValue = true
            jvmArgs(smokeJvmBounds)
            jvmArgs(
                "--module-path", engineOnly.asPath,
                "--enable-native-access=io.github.semyonsinchenko.ladybug4j.common,io.github.semyonsinchenko.ladybug4j.storage",
                "--illegal-native-access=deny",
            )
            mainModule = "io.github.semyonsinchenko.ladybug4j.main"
            mainClass = "io.github.semyonsinchenko.ladybug4j.main.Launcher"
            args("inspect", smokeFixture.asFile.absolutePath)
        }
        if (inspect.result.get().exitValue != 2 ||
            !inspect.standardError.asText.get().contains("needs the tools module")
        ) {
            throw GradleException(
                "modulePathSmoke (inspect without tools): expected exit 2 naming the tools module, got " +
                    "${inspect.result.get().exitValue}\nstderr:\n${inspect.standardError.asText.get()}"
            )
        }
        logger.lifecycle("modulePathSmoke (inspect without tools): refused")
    }
}

tasks.named("check") { dependsOn(modulePathSmoke) }

// The published coordinates, resolved back from the build-local repository through the BOM alone
// (no versions on the module dependencies), with the configuration-wide exclusions only the
// published metadata carries (detached configurations do not get LadybugJvmPlugin's).
val publishedGroup = "io.github.semyonsinchenko"
val publishedModulePath = configurations.detachedConfiguration(
    dependencies.platform("$publishedGroup:ladybug4j-bom:${project.version}"),
    dependencies.create("$publishedGroup:ladybug4j-main"),
    dependencies.create("$publishedGroup:ladybug4j-arrow"),
).apply {
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
    }
}

val publicationCheck = tasks.register("publicationCheck") {
    group = "verification"
    description = "Publishes every runtime module and the BOM to build/repo, checks the BOM against the published modules and the locked runtime versions, and runs the module-path smoke from the published coordinates."
    timeout = Duration.ofMinutes(5)
    val publishingProjects = provider {
        rootProject.subprojects.filter { it.plugins.hasPlugin("ladybug4j.publish") }
    }
    dependsOn(publishingProjects.map { projects -> projects.map { it.tasks.named("publishAllPublicationsToBuildRepository") } })
    dependsOn(moduleSmoke.classesTaskName)
    val runtime = configurations.named("runtimeClasspath")
    // The optional Arrow Java adapter's runtime adds the Arrow pins to the BOM.
    val adapterRuntime = project(":arrow").configurations.named("runtimeClasspath")
    val arrowModuleRequirements = configurations.detachedConfiguration(
        dependencies.create(libs.arrow.vector.get()),
    ).filter { it.name.startsWith("commons-codec-") || it.name.startsWith("jackson-datatype-jsr310-") }
    val repository = rootProject.layout.buildDirectory.dir("repo")
    inputs.files(moduleSmoke.output).withPropertyName("smokeClasses")
    inputs.file(smokeFixture).withPropertyName("fixture")
    doLast {
        fun pom(artifact: String): org.w3c.dom.Document {
            val file = repository.get().file("${publishedGroup.replace('.', '/')}/$artifact/${project.version}/$artifact-${project.version}.pom").asFile
            if (!file.isFile) throw GradleException("publicationCheck: $artifact was not published ($file)")
            return javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        }
        fun org.w3c.dom.Element.child(name: String): String =
            getElementsByTagName(name).item(0)?.textContent?.trim() ?: ""
        fun dependencies(document: org.w3c.dom.Document): List<org.w3c.dom.Element> {
            val nodes = document.getElementsByTagName("dependency")
            return (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
        }

        val problems = mutableListOf<String>()
        // 1. The BOM names exactly the published modules and the locked third-party runtime.
        val bom = dependencies(pom("ladybug4j-bom")).associate { "${it.child("groupId")}:${it.child("artifactId")}" to it.child("version") }
        val modules = publishingProjects.get().filter { it.name != "bom" }.map { "$publishedGroup:ladybug4j-${it.name}" }.toSet()
        val bomModules = bom.keys.filter { it.startsWith("$publishedGroup:") }.toSet()
        if (bomModules != modules) problems += "BOM modules ${bomModules.sorted()} differ from the published modules ${modules.sorted()}"
        val locked = (runtime.get().incoming.resolutionResult.allComponents +
            adapterRuntime.get().incoming.resolutionResult.allComponents)
            .mapNotNull { it.moduleVersion }
            .filter { it.group != publishedGroup && it.group != "" }
            .associate { "${it.group}:${it.name}" to it.version }
            .filterKeys { !it.endsWith(":jackson-bom") }
        val bomExternal = bom.filterKeys { !it.startsWith("$publishedGroup:") }
        if (bomExternal != locked) problems += "BOM third-party pins $bomExternal differ from the locked runtime of main and the Arrow adapter $locked"
        //    Only the optional adapter depends on Arrow Java.
        for (module in modules.filter { it != "$publishedGroup:ladybug4j-arrow" }) {
            for (dependency in dependencies(pom(module.substringAfter(':')))) {
                if (dependency.child("groupId") == "org.apache.arrow") {
                    problems += "$module depends on ${dependency.child("artifactId")}; only ladybug4j-arrow may depend on Arrow Java"
                }
            }
        }
        // 2. Every published dependency keeps the two Arrow exclusions.
        for (module in modules) {
            for (dependency in dependencies(pom(module.substringAfter(':')))) {
                val excluded = dependency.getElementsByTagName("exclusion").let { list ->
                    (0 until list.length).map { (list.item(it) as org.w3c.dom.Element).child("artifactId") }.toSet()
                }
                if (!excluded.containsAll(setOf("commons-codec", "jackson-datatype-jsr310"))) {
                    problems += "$module: dependency ${dependency.child("artifactId")} lacks the commons-codec and jackson-datatype-jsr310 exclusions"
                }
            }
        }
        // 3. Every module a published module requires transitively is a compile-scope dependency
        //    of its POM, so Maven and Gradle consumers compile against what JPMS lets them read.
        val artifactOfModule = mapOf(
            "org.apache.arrow.c" to "arrow-c-data",
            "org.apache.arrow.vector" to "arrow-vector",
            "org.apache.arrow.memory.core" to "arrow-memory-core",
        )
        //    The descriptor is read from module-info.java: the daemon JVM may predate the class files.
        val transitive = Regex("""requires\s+transitive\s+([\w.]+)\s*;""")
        for (published in publishingProjects.get().filter { it.name != "bom" }) {
            val artifact = "ladybug4j-${published.name}"
            val scopes = dependencies(pom(artifact)).associate { it.child("artifactId") to it.child("scope") }
            val descriptor = published.extensions.getByType<SourceSetContainer>().getByName("main").java.srcDirs
                .map { it.resolve("module-info.java") }.first { it.isFile }.readText()
            for (requires in transitive.findAll(descriptor).map { it.groupValues[1] }) {
                val needed = artifactOfModule[requires]
                    ?: requires.removePrefix("io.github.semyonsinchenko.ladybug4j.").let { "ladybug4j-$it" }
                if (scopes[needed] != "compile") {
                    problems += "$artifact requires transitive $requires, but its POM has $needed with scope '${scopes[needed]}', expected compile"
                }
            }
        }
        if (problems.isNotEmpty()) throw GradleException("publicationCheck:\n  " + problems.joinToString("\n  "))

        // 4. The published coordinates resolve through the BOM and boot on the module path.
        val resolved = publishedModulePath.files
        val names = resolved.map { it.name }
        for (module in listOf("codegen", "tools", "regex", "main", "arrow")) {
            if (names.none { it.startsWith("ladybug4j-$module-") }) throw GradleException("publicationCheck: ladybug4j-$module missing from the resolved module path $names")
        }
        if (names.any { it.startsWith("commons-codec-") || it.startsWith("jackson-datatype-jsr310-") }) {
            throw GradleException("publicationCheck: the published metadata lost the Arrow exclusions: $names")
        }
        val output = providers.javaexec {
            executable = smokeLauncher.get().executablePath.asFile.absolutePath
            isIgnoreExitValue = true
            classpath(moduleSmoke.output.classesDirs)
            mainClass = "io.github.semyonsinchenko.ladybug4j.smoke.ModulePathSmoke"
            jvmArgs(smokeJvmBounds)
            jvmArgs(
                "--module-path", (files(resolved) + arrowModuleRequirements).asPath,
                "--add-modules", "io.github.semyonsinchenko.ladybug4j.main,io.github.semyonsinchenko.ladybug4j.arrow,io.github.semyonsinchenko.ladybug4j.codegen,io.github.semyonsinchenko.ladybug4j.tools,org.safere,jdk.incubator.vector",
                "--add-exports",
                "io.github.semyonsinchenko.ladybug4j.main/io.github.semyonsinchenko.ladybug4j.main.client=ALL-UNNAMED",
                "--enable-native-access=io.github.semyonsinchenko.ladybug4j.common,io.github.semyonsinchenko.ladybug4j.storage,org.apache.arrow.c",
                "--illegal-native-access=deny",
                "--add-opens=java.base/java.nio=org.apache.arrow.memory.core",
            )
            args(smokeFixture.asFile.absolutePath, smokeWatchdogSeconds.toString(), "generated")
        }
        val exit = output.result.get().exitValue
        if (exit != 0) {
            throw GradleException(
                "publicationCheck (module path from the published coordinates) failed (exit $exit)\n" +
                    "stdout:\n${output.standardOutput.asText.get()}\nstderr:\n${output.standardError.asText.get()}"
            )
        }
        logger.lifecycle("publicationCheck: ${modules.size} modules and the BOM published; ${output.standardOutput.asText.get().trim()}")
    }
}

tasks.named("check") { dependsOn(publicationCheck) }
