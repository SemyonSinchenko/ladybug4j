plugins {
    id("ladybug4j.locking")
    id("ladybug4j.jmh-root")
    base
    distribution
}

// google-java-format runs directly through a pinned JavaExec classpath
// (gjf + its transitive guava/commonmark tooling) instead of a formatter
// plugin: the classpath is explicit and the check exits non-zero on drift.
val formatter = configurations.create("formatter") {
    isCanBeConsumed = false
    isTransitive = true
    attributes {
        // guava's module metadata splits android/jre variants; without the
        // java plugin the root project has no default environment attribute,
        // so name it (and the usage) explicitly.
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(
            org.gradle.api.attributes.java.TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
            objects.named(org.gradle.api.attributes.java.TargetJvmEnvironment.STANDARD_JVM),
        )
    }
}

dependencies {
    // Artifact-pinned formatter classpath: google-java-format 1.37 needs its
    // own runtime (guava, commonmark + gfm-tables) and Gradle cannot resolve
    // guava's variants for a tool classpath, so the four jars are pinned
    // directly. Every jar is checksum-covered by verification-metadata.xml.
    formatter(libs.google.java.format) { isTransitive = false }
    formatter(libs.guava) { isTransitive = false }
    formatter(libs.commonmark) { isTransitive = false }
    formatter(libs.commonmark.ext.gfm.tables) { isTransitive = false }
}

val formatterExports = listOf(
    "--add-exports", "jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
)

fun projectJavaSources(): List<File> = fileTree(rootDir) {
    include("**/src/**/*.java")
    exclude("**/build/**", "ladybug/**", ".build-cache/**")
    // Human-owned contract tables keep their column layout; contract.sha256 guards them instead.
    exclude("common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/contract/**")
}.files.sorted()

tasks.register<JavaExec>("formatJava") {
    group = "verification"
    description = "Formats all Java sources with google-java-format."
    classpath(formatter)
    mainClass = "com.google.googlejavaformat.java.Main"
    jvmArgs(formatterExports)
    doFirst {
        args("-i")
        args(projectJavaSources().map { it.absolutePath })
    }
}

tasks.register<JavaExec>("checkFormat") {
    group = "verification"
    description = "Fails when Java sources are not google-java-format clean."
    classpath(formatter)
    mainClass = "com.google.googlejavaformat.java.Main"
    jvmArgs(formatterExports)
    doFirst {
        args("--dry-run", "--set-exit-if-changed")
        args(projectJavaSources().map { it.absolutePath })
    }
}

tasks.register("format") {
    group = "verification"
    description = "Formats all Java sources (google-java-format)."
    dependsOn("formatJava")
}

tasks.named("check") {
    dependsOn("checkFormat")
    // The build-logic TestKit tests (JmhPluginTest) cover the `jmh` entry point.
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
}

tasks.register("integrationTest") {
    group = "verification"
    description = "Launcher launch smoke plus the main-module test suite."
    dependsOn(":main:test")
}

tasks.register("installShellDist") {
    group = "distribution"
    description = "Installs the ladybug4j launcher distribution locally."
    dependsOn("installDist")
}

tasks.register("benchmark") {
    group = "benchmark"
    description = "Full benchmark runs are maintainer-only (AWS)."
    doLast {
        throw GradleException(
            "Full benchmark runs (30-query warm/cold matrix, SF1) run on the maintainer's AWS " +
                "environment, not locally. See openspec/changes/24-run-ldbc-benchmark and the " +
                "benchmark stage documentation for the reproducible procedure."
        )
    }
}

allprojects {
    group = "io.github.semyonsinchenko"
    version = "0.1.0"

    apply(plugin = "ladybug4j.locking")
}

// The root distribution carries the launcher and start scripts. The shell and
// inspector tools join it in their roadmap stages.
distributions {
    main {
        contents {
            from(project(":main").layout.buildDirectory.dir("install/ladybug4j"))
            from("LICENSE", "THIRD_PARTY_NOTICES.md", "build-manifest.json")
            from("licenses") { into("licenses") }
            from("parser/provenance") { into("provenance/grammar") }
            from("benchmark/harness/workload/provenance.yaml") {
                into("provenance/workload")
            }
            from("benchmark/harness/workload/checksums.json") {
                into("provenance/workload")
            }
        }
    }
}

tasks.named("installDist") {
    dependsOn(":main:installDist", "checkBuildManifest")
}

tasks.named("assemble") { dependsOn(":main:fatJar") }

// Archive and install tasks consume the same fully assembled distribution.
tasks.named("distZip") { dependsOn(":main:installDist", "checkBuildManifest") }
tasks.named("distTar") { dependsOn(":main:installDist", "checkBuildManifest") }

val checkProvenance = tasks.register<Exec>("checkProvenance") {
    group = "verification"
    description = "Verifies copied grammar and workload files against recorded checksums."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/verify-provenance.py")
}

val checkAttributionFiles = tasks.register("checkAttributionFiles") {
    group = "verification"
    description = "Fails when required licensing and attribution files are missing."
    doLast {
        val required = listOf(
            "LICENSE",
            "THIRD_PARTY_NOTICES.md",
            "licenses/ladybug-MIT.txt",
            "licenses/openCypher-Apache-2.0.txt",
            "licenses/graph-benchmark-ldbc-MIT.txt",
            "licenses/CC-BY-4.0.txt",
            "licenses/antlr4-runtime-BSD-3-Clause.txt",
            "licenses/flatbuffers-Apache-2.0.txt",
            "licenses/janino-BSD-3-Clause.txt",
            "benchmark/harness/workload/schema-generation/LICENSE",
            "parser/provenance/grammar.yaml",
            "parser/provenance/checksums.json",
            "parser/provenance/generated-sources.json",
            "benchmark/harness/workload/provenance.yaml",
            "benchmark/harness/workload/checksums.json",
        )
        val missing = required.filterNot { file(it).isFile }
        require(missing.isEmpty()) { "missing attribution files: $missing" }
    }
}

val generateBuildManifest = tasks.register<Exec>("generateBuildManifest") {
    group = "build"
    description = "Generates the machine-readable build manifest (build-manifest.json)."
    commandLine("python3", "tools/generate-build-manifest.py")
}

val checkBuildManifest = tasks.register<Exec>("checkBuildManifest") {
    group = "verification"
    description = "Fails when build-manifest.json is stale or hand-edited."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/generate-build-manifest.py", "--check")
}

val checkCatalogFixtures = tasks.register<Exec>("checkCatalogFixtures") {
    group = "verification"
    description = "Verifies the committed catalog fixtures against their manifest (hashes, facts, and required coverage)."
    commandLine("timeout", "120", "python3", "tools/offline_check.py", "tools/generate-catalog-fixtures.py", "--check")
}

val checkIndexFixtures = tasks.register<Exec>("checkIndexFixtures") {
    group = "verification"
    description = "Verifies committed index fixtures, negative mutations, and required coverage."
    commandLine("timeout", "120", "python3", "tools/offline_check.py", "tools/generate-index-fixtures.py", "--check")
}

val checkStringKernelFixtures = tasks.register<Exec>("checkStringKernelFixtures") {
    group = "verification"
    description = "Verifies committed native string-kernel oracle fixtures and coverage."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/generate-string-kernel-fixtures.py", "--check")
}

val checkParserFixtures = tasks.register<Exec>("checkParserFixtures") {
    group = "verification"
    description = "Verifies the committed parser oracle corpus, expectations, and manifest."
    commandLine("timeout", "120", "python3", "tools/offline_check.py", "tools/generate-parser-fixtures.py", "--check")
}

val checkBinderFixtures = tasks.register<Exec>("checkBinderFixtures") {
    group = "verification"
    description = "Verifies the committed binder oracle corpus, expectations, and manifest."
    commandLine("timeout", "120", "python3", "tools/offline_check.py", "tools/generate-binder-fixtures.py", "--check")
}

val checkPlannerFixtures = tasks.register<Exec>("checkPlannerFixtures") {
    group = "verification"
    description = "Verifies the committed planner native-fact manifest."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/generate-planner-fixtures.py", "--check")
}

val checkOptimizerFixtures = tasks.register<Exec>("checkOptimizerFixtures") {
    group = "verification"
    description = "Verifies the committed optimizer fixture database and manifest offline (hash, size budget, coverage, cited facts)."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/generate-optimizer-fixtures.py", "--check-offline")
}

val checkExpressionFixtures = tasks.register<Exec>("checkExpressionFixtures") {
    group = "verification"
    description = "Verifies the committed expression fixture manifest and cases file offline (coverage, cited facts, staleness)."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/generate-expression-fixtures.py", "--check-offline")
}

val checkPipelineFixtures = tasks.register<Exec>("checkPipelineFixtures") {
    group = "verification"
    description = "Verifies the committed pipeline fixture manifest offline (database identity, cited facts, oracle query list, staleness)."
    commandLine("timeout", "60", "python3", "tools/offline_check.py", "tools/generate-pipeline-fixtures.py", "--check-offline")
}

val checkMidScaleFixture = tasks.register<Exec>("checkMidScaleFixture") {
    group = "verification"
    description = "Verifies the committed mid-scale fixture against its manifest (size, hash, no pending artifacts, coverage)."
    commandLine(
        "timeout", "120", "python3", "tools/offline_check.py",
        "tools/generate-node-scan-fixtures.py", "--profile", "mid-scale", "--check",
    )
}

val checkDependencyEdges = tasks.register("checkDependencyEdges") {
    group = "verification"
    description = "Fails when a declared Gradle project dependency is outside the default-deny edge table."
    doLast {
        val edges = groovy.json.JsonSlurper().parse(file("main/src/test/resources/dependency-edges.json")) as Map<*, *>
        @Suppress("UNCHECKED_CAST")
        val allowed = edges["allowed"] as Map<String, List<String>>
        @Suppress("UNCHECKED_CAST")
        val buildSupport = edges["build-support-projects"] as List<String>
        val offenders = mutableListOf<String>()
        var declaredEdges = 0
        for (project in allprojects) {
            if (project == rootProject) {
                continue
            }
            val name = project.name
            if (name in buildSupport) {
                continue
            }
            if (!allowed.containsKey(name)) {
                offenders += "project :$name is not classified in the dependency edge table"
                continue
            }
            for (configuration in project.configurations) {
                for (dependency in configuration.dependencies.withType(ProjectDependency::class.java)) {
                    val target = dependency.path.removePrefix(":")
                    // java-test-fixtures makes a project's fixtures depend on its own main output;
                    // that is not a cross-layer edge.
                    if (target == name) {
                        continue
                    }
                    declaredEdges++
                    if (target !in (allowed[name] ?: emptyList())) {
                        offenders += ":$name -> :$target is not an allowed runtime edge"
                    }
                }
            }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException(
                "dependency-direction violations (see main/src/test/resources/dependency-edges.json):\n  " +
                    offenders.joinToString("\n  ")
            )
        }
        logger.lifecycle("checked $declaredEdges project dependency edges against the default-deny table")
    }
}

val checkNoDynamicVersions = tasks.register("checkNoDynamicVersions") {
    group = "verification"
    description = "Fails when a build file or catalog declares a dynamic dependency version."
    val banned = Regex("""(?i)([\w.+-]*[+\]\)]\s*$|latest\.?(integration|release)?|\bsnapshot\b)""")
    val coordinate = Regex(""""([^":\n]+):([^":\n]+):([^":\n]+)"""")
    val assignment = Regex("""^\s*[\w.-]+\s*=\s*"([^"]+)"""")
    val sectionHeader = Regex("""^\s*\[([^\]]+)\]\s*$""")
    val offenders = mutableListOf<String>()

    fun checkCandidate(path: String, lineNo: Int, candidate: String) {
        val version = candidate.trim()
        if (banned.containsMatchIn(version)) {
            offenders += "$path:$lineNo $version"
        }
    }

    doLast {
        val sources = fileTree(rootDir) {
            include(
                "build.gradle.kts",
                "settings.gradle.kts",
                "gradle/libs.versions.toml",
                "*/build.gradle.kts",
                "*/settings.gradle.kts",
                "build-logic/**/*.gradle.kts",
                "build-logic/**/*.toml",
                "build-logic/src/**/*.kt",
            )
            exclude("**/build/**", "**/.gradle/**")
        }.files.map { it.path }

        for (path in sources) {
            val f = file(path)
            if (!f.isFile) continue
            var section = ""
            f.readLines().forEachIndexed { i, raw ->
                val line = raw.substringBefore("//").substringBefore("#")
                sectionHeader.find(line)?.let { section = it.groupValues[1] }
                coordinate.findAll(line).forEach { m -> checkCandidate(path, i + 1, m.groupValues[3]) }
                if (path.endsWith("libs.versions.toml")) {
                    if (section.equals("versions", ignoreCase = true)) {
                        Regex("\\\"([^\\\"]+)\\\"").findAll(line).forEach { match ->
                            checkCandidate(path, i + 1, match.groupValues[1])
                        }
                    } else {
                        assignment.find(line)?.let { m ->
                            val value = m.groupValues[1]
                            if (value.contains(':')) {
                                // module = "group:artifact:version" notation
                                checkCandidate(path, i + 1, value.substringAfterLast(':'))
                            }
                        }
                    }
                }
            }
        }
        val requirements = file("benchmark/harness/requirements.txt")
        val logicalRequirements = requirements.readLines()
            .map { it.substringBefore("#").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .replace("\\\n", " ")
            .lines()
            .filter { it.isNotBlank() }
        logicalRequirements.forEachIndexed { i, requirement ->
            if (!requirement.contains("==") || !requirement.contains("--hash=sha256:")) {
                offenders += "${requirements.path}:${i + 1} Python requirement must use == and --hash=sha256"
            }
        }

        require(offenders.isEmpty()) {
            "dynamic dependency versions are not allowed; pinned updates go through a reviewed change:" +
                offenders.joinToString("\n  ", prefix = "\n  ")
        }
    }
}

// Native oracle runs are opt-in: they must never be reachable from check, build, test, or
// integrationTest, only named explicitly.
val nativeOracleTasks = setOf(
    ":benchmark:fetchLadybug",
    ":benchmark:buildNative",
    ":benchmark:generateFixtures",
    ":benchmark:differentialTest",
)
val offlineGuard = file("tools/offline_check.py")
var guardedVerifierCount = 0

// An Exec is guarded when its command line is `[timeout <n>] python3 <tools/offline_check.py> ...`,
// with the guard path resolved against the task's working directory.
fun isGuardedVerifier(task: Exec): Boolean {
    val command = task.commandLine.toList()
    val rest = if (command.firstOrNull() == "timeout") command.drop(2) else command
    return rest.size >= 3 && rest[0] == "python3" &&
        task.workingDir.resolve(rest[1]).canonicalFile == offlineGuard.canonicalFile
}

val checkOfflineVerifiers = tasks.register("checkOfflineVerifiers") {
    group = "verification"
    description = "Fails before execution when check reaches an unguarded Exec or a native oracle task."
    doLast {
        logger.lifecycle(
            "checked $guardedVerifierCount Exec tasks reachable from check/build/test/integrationTest: " +
                "all run under tools/offline_check.py"
        )
    }
}

// Inspects the real task graph, so the failure happens before any offending task runs.
gradle.taskGraph.whenReady {
    val graph = this
    val roots = graph.allTasks.filter { it.name in setOf("check", "build", "test", "integrationTest") }
    // Each reachable task maps to the first root that reaches it, for the diagnostic.
    val reachedFrom = linkedMapOf<Task, Task>()
    for (root in roots) {
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val task = pending.removeFirst()
            if (reachedFrom.putIfAbsent(task, root) == null) {
                // Tasks excluded with -x are still reported as dependencies but have no plan entry.
                pending.addAll(graph.getDependencies(task).filter { graph.hasTask(it) })
            }
        }
    }
    val offenders = mutableListOf<String>()
    var guarded = 0
    for ((task, root) in reachedFrom) {
        if (task.path in nativeOracleTasks) {
            offenders += "${task.path} runs the native oracle and must not be a dependency of ${root.path}"
        } else if (task is Exec) {
            if (isGuardedVerifier(task)) {
                guarded++
            } else {
                offenders += "${task.path} runs `${task.commandLine.joinToString(" ")}` outside tools/offline_check.py"
            }
        }
    }
    if (offenders.isNotEmpty()) {
        throw GradleException("check would reach native processes:\n  " + offenders.joinToString("\n  "))
    }
    guardedVerifierCount = guarded
}

tasks.named("check") {
    dependsOn(
        checkOfflineVerifiers,
        checkProvenance,
        checkAttributionFiles,
        checkNoDynamicVersions,
        checkBuildManifest,
        checkCatalogFixtures,
        checkIndexFixtures,
        checkStringKernelFixtures,
        checkParserFixtures,
        checkBinderFixtures,
        checkPlannerFixtures,
        checkOptimizerFixtures,
        checkExpressionFixtures,
        checkPipelineFixtures,
        checkMidScaleFixture,
        checkDependencyEdges,
        ":main:checkRuntimeDependencies",
        ":benchmark:compatibilityFixtures",
    )
}
