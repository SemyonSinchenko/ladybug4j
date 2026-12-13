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
    // Vendored RE2/J keeps its upstream formatting (re2j/provenance.yaml).
    exclude("re2j/**")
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
            "licenses/re2j-BSD-3-Clause.txt",
            "re2j/provenance.yaml",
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

val checkDatasetManifest = tasks.register<Exec>("checkDatasetManifest") {
    group = "verification"
    description = "Verifies the dataset manifest offline (pins, workload checksums, SF0.1 result coverage, prebuilt refusal self-tests)."
    commandLine(
        "timeout", "60", "python3", "tools/offline_check.py",
        "benchmark/harness/datasets/datasets.py", "--check-offline",
    )
}

val checkTypedData = tasks.register<Exec>("checkTypedData") {
    group = "verification"
    description = "Self-tests the typed benchmark generator (no negative zero, order-independent floating group-by aggregates, current query files)."
    commandLine(
        "timeout", "120", "python3", "tools/offline_check.py",
        "benchmark/harness/types/generate.py", "check",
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

// Semantic-module tests read native
// fixtures only as listed exceptions with their open-question categories, and main tests only as
// listed readers with their permanent-suite area or storage reason.
val checkSemanticFixtureReaders = tasks.register("checkSemanticFixtureReaders") {
    group = "verification"
    description = "Fails when a test reads native fixtures outside the committed reader lists."
    doLast {
        val listFile = file("gradle/semantic-fixture-readers.json")
        val config = groovy.json.JsonSlurper().parse(listFile) as Map<*, *>
        @Suppress("UNCHECKED_CAST")
        fun strings(key: String) = config[key] as List<String>
        @Suppress("UNCHECKED_CAST")
        fun entries(key: String) = config[key] as List<Map<String, Any>>
        val fixturePath = Regex("""[A-Za-z0-9_./-]*native-v49[A-Za-z0-9_./-]*""")

        // Class name -> where and what, for every source under roots naming one of the markers.
        fun readersUnder(roots: List<Pair<String, File>>, markers: List<String>): Map<String, String> {
            val patterns = markers.map { Regex("(?<![A-Za-z0-9_])" + Regex.escape(it) + "(?![A-Za-z0-9_])") }
            val readers = sortedMapOf<String, String>()
            for ((label, root) in roots) {
                if (!root.isDirectory) {
                    continue
                }
                root.walkTopDown().filter { it.isFile && it.name.endsWith(".java") }.forEach { source ->
                    val text = source.readText()
                    val found = markers.filterIndexed { i, _ -> patterns[i].containsMatchIn(text) }
                    if (found.isNotEmpty()) {
                        val className = source.relativeTo(root).path.removeSuffix(".java").replace(File.separatorChar, '.')
                        val paths = fixturePath.findAll(text).map { it.value }.toSortedSet()
                        val what = (paths + found.filter { it != "native-v49" }).joinToString(", ")
                        readers[className] = "$label: $what"
                    }
                }
            }
            return readers
        }

        val failures = mutableListOf<String>()
        fun compare(kind: String, readers: Map<String, String>, listed: Map<String, String>) {
            for ((className, what) in readers) {
                if (className !in listed) {
                    failures += "$className reads native fixtures and is not on the $kind list ($what)"
                }
            }
            for (className in listed.keys) {
                if (className !in readers) {
                    failures += "$className is on the $kind list but no longer reads a native fixture"
                }
            }
            for ((className, reason) in listed.toSortedMap()) {
                logger.lifecycle("native fixture reader $className: $reason")
            }
        }

        val categories = strings("categories").toSet()
        val exceptions = sortedMapOf<String, String>()
        for (entry in entries("exceptions")) {
            val className = entry.getValue("class") as String
            @Suppress("UNCHECKED_CAST")
            val named = (entry["categories"] as List<String>?).orEmpty()
            if (named.isEmpty() || !categories.containsAll(named)) {
                failures += "$className names no category or an unknown one, $named; known are $categories"
            }
            exceptions[className] = "${named.joinToString("/")}: ${entry.getValue("reason")}"
        }
        val semanticRoots = strings("projects").flatMap { projectName ->
            listOf("test", "testFixtures").map { "$projectName/src/$it" to file("$projectName/src/$it/java") }
        }
        val semanticReaders = readersUnder(semanticRoots, strings("markers"))
        compare("exception", semanticReaders, exceptions)

        val areas = strings("areas").toSet()
        val storageReasons = strings("storageReasons").toSet()
        val mainReaders = sortedMapOf<String, String>()
        for (entry in entries("mainReaders")) {
            val className = entry.getValue("class") as String
            val area = entry["area"] as String?
            val storage = entry["storage"] as String?
            val label =
                when {
                    area != null && storage == null && area in areas -> "area $area"
                    storage != null && area == null && storage in storageReasons -> "storage $storage"
                    else -> {
                        failures +=
                            "$className names neither one permanent-suite area of $areas nor one storage reason of $storageReasons"
                        "invalid"
                    }
                }
            mainReaders[className] = "$label: ${entry.getValue("reason")}"
        }
        val mainTestReaders = readersUnder(listOf("main/src/test" to file("main/src/test/java")), strings("mainMarkers"))
            .filterKeys { !it.endsWith(".main.testing.NativeFixtures") }
        compare("main reader", mainTestReaders, mainReaders)

        if (failures.isNotEmpty()) {
            throw GradleException(
                "native fixture readers (see gradle/semantic-fixture-readers.json):\n  " +
                    failures.joinToString("\n  ")
            )
        }
        logger.lifecycle(
            "checked ${semanticReaders.size} semantic-module readers against ${exceptions.size} exceptions " +
                "and ${mainTestReaders.size} main readers against ${mainReaders.size} entries"
        )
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

// The companion Python package under python/. python/ is not a Gradle
// subproject: these tasks vendor the fat jar into it, build its wheel, and run its pytest suite in
// a virtual environment installed from the hash-checked lockfiles. They are not Exec tasks: they
// are not fixture verifiers, and the suite's own conftest guard keeps it hermetic.
val pythonDir = layout.projectDirectory.dir("python")
val pythonJarDir = pythonDir.dir("src/ladybug4j/jars")
val pythonLockfiles = listOf(
    pythonDir.file("requirements.lock"),
    pythonDir.file("requirements-dev.lock"),
    pythonDir.file("requirements-cli.lock"),
)
val pythonBuildDir = layout.buildDirectory.dir("python")

val vendorPythonJar = tasks.register<Sync>("vendorPythonJar") {
    group = "build"
    description = "Copies the fat jar into python/src/ladybug4j/jars, replacing any other jar there."
    from(project(":main").tasks.named("fatJar"))
    into(pythonJarDir)
    preserve { include(".gitkeep") }
    // Up-to-date checks ignore files the task did not write, so a stray jar would survive.
    doNotTrackState("a jar placed in the directory by hand must always be removed")
}

val checkPythonLockfiles = tasks.register("checkPythonLockfiles") {
    group = "verification"
    description = "Fails when a Python lockfile entry lacks an exact == version or a --hash."
    inputs.files(pythonLockfiles)
    doLast {
        val offenders = mutableListOf<String>()
        for (lockfile in pythonLockfiles.map { it.asFile }) {
            if (!lockfile.isFile) {
                offenders += "${lockfile.path} is missing"
                continue
            }
            // A logical entry spans its backslash-continued hash lines.
            val entries = lockfile.readText().replace("\\\n", " ").lines()
                .map { it.substringBefore("#").trim() }
                .filter { it.isNotEmpty() }
            for (entry in entries) {
                val name = entry.substringBefore(" ")
                if (!Regex("""^[A-Za-z0-9._-]+(\[[A-Za-z0-9,._-]+\])?==[A-Za-z0-9.+!_-]+$""").matches(name)) {
                    offenders += "${lockfile.path}: $name does not pin an exact == version"
                }
                if (!entry.contains("--hash=sha256:")) {
                    offenders += "${lockfile.path}: $name has no --hash=sha256 distribution hash"
                }
            }
        }
        if (offenders.isNotEmpty()) {
            throw GradleException("Python lockfile violations:\n  " + offenders.joinToString("\n  "))
        }
    }
}

// The interpreter is -Ppython=<path>, else python3 on PATH; null with the reason when it is absent
// or older than CPython 3.11. Probed once per build, at execution time.
val pythonInterpreter: Pair<String?, String> by lazy {
    val requested = (findProperty("python") as String?) ?: "python3"
    val probe = try {
        providers.exec {
            commandLine("timeout", "30", requested, "-c",
                "import sys, platform; print(platform.python_implementation(), *sys.version_info[:2])")
            isIgnoreExitValue = true
        }.let { it.result.get().exitValue to it.standardOutput.asText.get().trim() }
    } catch (failure: Exception) {
        -1 to ""
    }
    val parts = probe.second.split(" ")
    val how = "install CPython 3.11 or newer, or pass -Ppython=<path to a CPython 3.11+ interpreter>"
    when {
        probe.first != 0 || parts.size != 3 ->
            null to "no Python interpreter `$requested` could be run; $how"
        parts[0] != "CPython" || parts[1].toInt() != 3 || parts[2].toInt() < 11 ->
            null to "`$requested` is ${parts[0]} ${parts[1]}.${parts[2]}, not CPython 3.11 or newer; $how"
        else -> requested to "${parts[0]} ${parts[1]}.${parts[2]}"
    }
}

fun pythonAvailable(task: Task): Boolean {
    val (interpreter, reason) = pythonInterpreter
    if (interpreter == null) {
        task.logger.warn("${task.path} SKIPPED: $reason")
    }
    return interpreter != null
}

// A virtual environment per dev-lockfile content, so a lock update never reuses stale packages.
fun pythonEnvironment(): File {
    val lock = pythonLockfiles[1].asFile
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(lock.readBytes())
        .joinToString("") { "%02x".format(it) }.take(16)
    val venv = pythonBuildDir.get().dir("venv-$digest").asFile
    val installed = venv.resolve(".installed")
    // A venv's bin/python links to the interpreter that created it; a venv made on another
    // machine (such as a dev container sharing build/) has a dangling link here.
    if (!installed.isFile || !venv.resolve("bin/python").canExecute()) {
        venv.deleteRecursively()
        providers.exec {
            commandLine("timeout", "120", pythonInterpreter.first!!, "-m", "venv", venv.path)
        }.result.get().assertNormalExitValue()
        providers.exec {
            commandLine("timeout", "600", venv.resolve("bin/python").path, "-m", "pip", "install",
                "--disable-pip-version-check", "--require-hashes", "--no-deps", "-r", lock.path)
        }.result.get().assertNormalExitValue()
        installed.writeText(lock.readText())
    }
    return venv
}

val pythonJdk = provider {
    project(":main").extensions.getByType<JavaToolchainService>()
        .launcherFor { languageVersion = JavaLanguageVersion.of(25) }.get().metadata.installationPath.asFile
}

// Java test-support classes that only the Python suite loads, next to the vendored jar and never
// inside it: the nested result stream producer of the bridge stress tests. The suite
// appends this directory to the embedded JVM's class path through LADYBUG4J_TEST_CLASSES.
val pythonTestClasses = tasks.register<Sync>("pythonTestClasses") {
    group = "verification"
    description = "Copies the Java test-support classes the Python tests load into build/python/test-classes."
    from(project(":main").extensions.getByType<SourceSetContainer>().named("test").map { it.output.classesDirs }) {
        include("io/github/semyonsinchenko/ladybug4j/main/client/NestedTestStreams*.class")
    }
    into(pythonBuildDir.map { it.dir("test-classes") })
}

// `pythonTest` runs the pytest tests not marked slow and is part of `check`; `pythonSlowTest` runs
// the slow ones and is part of `slowCheck`.
fun registerPytest(name: String, what: String, markers: String, reportName: String) = tasks.register(name) {
    group = "verification"
    description = "Runs $what of the Python package against the JDK 25 toolchain (skipped without CPython 3.11+)."
    timeout = java.time.Duration.ofMinutes(10)
    dependsOn(vendorPythonJar, pythonTestClasses, checkPythonLockfiles)
    onlyIf("a CPython 3.11 or newer interpreter is available") { pythonAvailable(it) }
    inputs.files(vendorPythonJar).withPropertyName("vendoredJar")
    inputs.files(pythonTestClasses).withPropertyName("testClasses")
    inputs.files(pythonLockfiles).withPropertyName("lockfiles")
    inputs.dir(pythonDir.dir("src")).withPropertyName("sources")
    inputs.dir(pythonDir.dir("tests")).withPropertyName("tests")
    inputs.file(pythonDir.file("pyproject.toml"))
    inputs.dir(layout.projectDirectory.dir("fixtures/native-v49/optimizer")).withPropertyName("optimizerFixtures")
    inputs.dir(layout.projectDirectory.dir("fixtures/native-v49/csr-scan")).withPropertyName("csrFixtures")
    val report = pythonBuildDir.map { it.file(reportName) }
    outputs.file(report)
    outputs.cacheIf { false }
    doLast {
        val venv = pythonEnvironment()
        val outcome = providers.exec {
            workingDir = pythonDir.asFile
            environment("JAVA_HOME", pythonJdk.get().path)
            environment("PYTHONPATH", pythonDir.dir("src").asFile.path)
            environment("PYTHONDONTWRITEBYTECODE", "1")
            environment("LADYBUG4J_TEST_CLASSES", pythonBuildDir.get().dir("test-classes").asFile.path)
            // Ends before the task timeout, which would not kill the child process.
            commandLine("timeout", "--kill-after=10", "570", venv.resolve("bin/python").path, "-m", "pytest",
                "-q", "-ra", "-m", markers, "--junitxml=${report.get().asFile.path}")
            isIgnoreExitValue = true
        }
        val exit = outcome.result.get().exitValue
        logger.lifecycle(outcome.standardOutput.asText.get())
        val errors = outcome.standardError.asText.get()
        if (errors.isNotBlank()) {
            logger.lifecycle(errors)
        }
        if (exit == 124 || exit == 137) {
            throw GradleException("pytest did not finish within 570 s and was stopped; see the output above and ${report.get().asFile}")
        }
        if (exit != 0) {
            throw GradleException("pytest failed with exit code $exit; see the output above and ${report.get().asFile}")
        }
    }
}

val pythonTest = registerPytest("pythonTest", "the pytest suite except slow tests", "not slow", "pytest-report.xml")
val pythonSlowTest = registerPytest("pythonSlowTest", "the slow pytest tests", "slow", "pytest-slow-report.xml")

tasks.register("pythonWheel") {
    group = "build"
    description = "Builds the ladybug4j wheel, with the jar of this tree vendored, into build/python/dist."
    dependsOn(vendorPythonJar)
    onlyIf("a CPython 3.11 or newer interpreter is available") { pythonAvailable(it) }
    inputs.files(vendorPythonJar).withPropertyName("vendoredJar")
    inputs.dir(pythonDir.dir("src")).withPropertyName("sources")
    inputs.files(pythonDir.file("pyproject.toml"), pythonDir.file("hatch_build.py")).withPropertyName("buildFiles")
    val dist = pythonBuildDir.map { it.dir("dist") }
    outputs.dir(dist)
    doLast {
        val venv = pythonEnvironment()
        dist.get().asFile.deleteRecursively()
        providers.exec {
            commandLine("timeout", "300", venv.resolve("bin/python").path, "-m", "pip", "wheel",
                "--disable-pip-version-check", "--no-deps", "--no-build-isolation",
                "-w", dist.get().asFile.path, pythonDir.asFile.path)
        }.result.get().assertNormalExitValue()
        logger.lifecycle("wrote ${dist.get().asFile.listFiles()?.joinToString { it.name }}")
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

// `slowCheck` is `check` plus the slow and allocation-budget tests of every module (registered by
// the JVM convention plugin) and the slow pytest tests.
tasks.register("slowCheck") {
    group = "verification"
    description = "Runs check, the slow tests, and the allocation-budget tests."
    dependsOn("check", pythonSlowTest)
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
        checkDatasetManifest,
        checkTypedData,
        checkDependencyEdges,
        checkSemanticFixtureReaders,
        ":main:checkRuntimeDependencies",
        ":benchmark:compatibilityFixtures",
        checkPythonLockfiles,
        pythonTest,
    )
}
