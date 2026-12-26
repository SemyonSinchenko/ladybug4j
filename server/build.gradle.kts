import java.time.Duration

plugins {
    java
    application
}

description = "Ladybug4j server: a Spring Boot application that serves one database to Bolt drivers"

// The server distribution is a class-path Spring Boot application, not a named
// module: it only wires the engine and the Bolt plugin with configuration, listeners and
// operations endpoints. No engine module or plugin depends on it, and its dependencies stay out
// of runtime-dependencies.json; server-dependencies.json lists them.
java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation(project(":bolt"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(libs.neo4j.java.driver)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    applicationName = "ladybug4j-server"
    mainClass = "io.github.semyonsinchenko.ladybug4j.server.LadybugServer"
    applicationDefaultJvmArgs =
        listOf("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    timeout.set(Duration.ofMinutes(10))
    systemProperty("ladybug4j.rootDir", rootProject.layout.projectDirectory.asFile.absolutePath)
}

// server-dependencies.json is the reviewed list of the distribution's external runtime artifacts,
// with their licenses; the check fails when the resolved runtime classpath drifts from it.
val serverDependenciesFile = layout.projectDirectory.file("server-dependencies.json").asFile
val serverRuntimeArtifacts = configurations.named("runtimeClasspath").map { it.incoming.artifacts }

val checkServerDependencies = tasks.register("checkServerDependencies") {
    group = "verification"
    description = "Fails when the server's resolved runtime artifacts differ from server-dependencies.json."
    inputs.file(serverDependenciesFile)
    inputs.files(configurations.named("runtimeClasspath")).withPropertyName("runtimeClasspath")
    doLast {
        val resolved = serverRuntimeArtifacts.get().artifacts.mapNotNull { artifact ->
            val id = artifact.id.componentIdentifier
            if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                "${id.group}:${id.module}" to id.version
            } else {
                null
            }
        }.toMap()
        @Suppress("UNCHECKED_CAST")
        val entries = (groovy.json.JsonSlurper().parse(serverDependenciesFile) as Map<String, Any?>)["artifacts"]
            as List<Map<String, Any?>>
        val listed = entries.associate { (it["module"] as String) to (it["version"] as String) }
        val offenders = mutableListOf<String>()
        if (entries.map { it["module"] as String } != entries.map { it["module"] as String }.sorted()) {
            offenders += "entries are not sorted by module"
        }
        entries.filter { (it["license"] as String?).isNullOrBlank() }.forEach { offenders += "${it["module"]} has no license" }
        for ((module, version) in resolved) {
            when (val pinned = listed[module]) {
                null -> offenders += "$module:$version is on the runtime classpath but not listed"
                version -> {}
                else -> offenders += "$module resolves to $version but the list pins $pinned"
            }
        }
        (listed.keys - resolved.keys).forEach { offenders += "$it is listed but no longer on the runtime classpath" }
        if (offenders.isNotEmpty()) {
            throw GradleException("server-dependencies.json:\n  " + offenders.joinToString("\n  "))
        }
        logger.lifecycle("checked ${resolved.size} server runtime artifacts against server-dependencies.json")
    }
}

tasks.named("check") { dependsOn(checkServerDependencies) }

// The distribution carries the project's license, notices and license texts next to its jars.
distributions {
    main {
        contents {
            from(rootProject.files("LICENSE", "LICENSE-APACHE", "LICENSE-WTFPL", "THIRD_PARTY_NOTICES.md"), serverDependenciesFile)
            from(rootProject.file("licenses")) { into("licenses") }
        }
    }
}

// make server-load: the multi-client load driver against a running server (BoltLoad's arguments
// come from -PloadArgs, separated by '|').
tasks.register<JavaExec>("boltLoad") {
    group = "verification"
    description = "Runs the multi-client Bolt load driver against a running server."
    classpath = sourceSets.named("test").get().runtimeClasspath
    mainClass = "io.github.semyonsinchenko.ladybug4j.server.BoltLoad"
    args = (findProperty("loadArgs") as String? ?: "").split("|").filter { it.isNotEmpty() }
    timeout.set(Duration.ofHours(1))
}
