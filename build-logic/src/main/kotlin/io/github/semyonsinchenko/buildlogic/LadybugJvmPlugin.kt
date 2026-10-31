package io.github.semyonsinchenko.buildlogic

import java.io.File
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType

/**
 * Baseline JVM configuration: JDK 25 toolchain and JUnit Platform tests. Every test JVM grants
 * native access, because storage reads database files through FFM `pread` and refuses to open
 * them without it.
 * Versions come from the root version catalog so this plugin never drifts
 * from the pins declared there.
 */
class LadybugJvmPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.plugins.apply("java")

        project.extensions.configure<JavaPluginExtension> {
            toolchain.languageVersion.set(JavaLanguageVersion.of(25))
        }

        val libs = project.extensions
            .getByType<VersionCatalogsExtension>()
            .named("libs")

        // Applied to every configuration, test classpaths included, so the whole suite proves
        // these Arrow transitives are unneeded.
        project.configurations.configureEach {
            // Only Arrow's ObjectMapperFactory (JSON rendering in ValueVector.toString) needs it.
            exclude(mapOf("group" to "com.fasterxml.jackson.datatype", "module" to "jackson-datatype-jsr310"))
            // Only Arrow's JsonFileReader/JsonFileWriter (JSON integration format) need it.
            exclude(mapOf("group" to "commons-codec", "module" to "commons-codec"))
        }

        project.dependencies {
            add("testImplementation", libs.findLibrary("junit-jupiter").get())
            add("testRuntimeOnly", libs.findLibrary("junit-platform-launcher").get())
        }

        project.tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            jvmArgs("--enable-native-access=ALL-UNNAMED")
        }

        registerRepeatTest(project)
    }

    /**
     * `repeatTest`: reruns one test class in fresh JVMs configured like the module's `test` task.
     * The properties are parsed when the task runs, so a malformed value fails only that task.
     */
    private fun registerRepeatTest(project: Project) {
        val providers = project.providers
        fun intProperty(name: String, default: Int) = providers.gradleProperty(name).map {
            it.trim().toIntOrNull() ?: throw GradleException("-P$name must be an integer, was '$it'")
        }.orElse(default)

        val test = project.tasks.named<Test>("test")
        project.tasks.register<RepeatTestTask>("repeatTest") {
            group = "verification"
            description = "Reruns one test class in fresh JVMs: -PrepeatClass=<class> [-PrepeatCount=<n>]"
            testClass.set(providers.gradleProperty("repeatClass"))
            testMethod.set(providers.gradleProperty("repeatMethod"))
            count.set(intProperty("repeatCount", 50))
            parallel.set(intProperty("repeatParallel", maxOf(1, Runtime.getRuntime().availableProcessors() / 2)))
            timeoutSeconds.set(intProperty("repeatTimeout", 600).map { it.toLong() })
            extraJvmArgs.set(
                providers.gradleProperty("repeatJvmArgs")
                    .map { args -> args.trim().split(Regex("\\s+")).filter { it.isNotEmpty() } }
                    .orElse(emptyList()),
            )
            // Read from the `test` task without depending on it: repeating must not run the suite.
            val testTask = project.provider { test.get() }
            javaExecutable.set(testTask.flatMap { it.javaLauncher }.map { it.executablePath.asFile.absolutePath })
            jvmArgs.set(testTask.map { it.allJvmArgs })
            environment.set(testTask.map { task -> task.environment.mapValues { it.value.toString() } })
            workingDir.set(testTask.map { project.layout.projectDirectory.dir(it.workingDir.absolutePath) })
            val testSourceSet = project.extensions.getByType<SourceSetContainer>().getByName("test")
            classpath.from(testSourceSet.runtimeClasspath)
            testClassesDirs.from(testSourceSet.output.classesDirs)
            launcherClasspath.from(RepeatLauncher::class.java.protectionDomain.codeSource.location.toURI().let(::File))
            modulePath.set(project.path)
            logDir.set(project.layout.buildDirectory.dir("repeat-test"))
        }
    }
}
