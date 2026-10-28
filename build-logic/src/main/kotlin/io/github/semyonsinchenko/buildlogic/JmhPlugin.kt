package io.github.semyonsinchenko.buildlogic

import java.io.File
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register

/**
 * Focused JMH microbenchmarks without a third-party plugin: a `jmh` source set that sees the main
 * classes, the pinned JMH annotation processor, and the module's `jmhRun` task. `jmhRun` is not a
 * command of its own: the root `jmh` task ([JmhRootPlugin]) resolves the preset, include regex, JFR
 * flag, and result directory, and runs every module's `jmhRun` one at a time. `check` compiles the
 * `jmh` sources so a benchmark cannot silently stop compiling, but runs none.
 */
class JmhPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.plugins.apply("java")
        val sourceSets = project.extensions.getByType<SourceSetContainer>()
        val main = sourceSets.getByName("main")
        val jmh = sourceSets.create("jmh") {
            compileClasspath += main.output
            runtimeClasspath += main.output
        }
        project.configurations.getByName(jmh.implementationConfigurationName)
            .extendsFrom(project.configurations.getByName(main.implementationConfigurationName))
        project.configurations.getByName(jmh.runtimeOnlyConfigurationName)
            .extendsFrom(project.configurations.getByName(main.runtimeOnlyConfigurationName))

        val libs = project.extensions.getByType<VersionCatalogsExtension>().named("libs")
        project.dependencies {
            add(jmh.implementationConfigurationName, libs.findLibrary("jmh-core").get())
            add(
                jmh.annotationProcessorConfigurationName,
                libs.findLibrary("jmh-generator-annprocess").get(),
            )
        }

        project.tasks.named("check") {
            dependsOn(jmh.classesTaskName)
        }

        val settings = project.rootProject.extensions.getByType(JmhRunSettings::class.java)
        val service = JmhRunService.service(project)
        project.tasks.register<JavaExec>("jmhRun") {
            description = "Runs this module's JMH benchmarks for the root `jmh` task."
            classpath = jmh.runtimeClasspath
            mainClass.set("org.openjdk.jmh.Main")
            jvmArgs("--enable-native-access=ALL-UNNAMED")
            timeout.set(settings.preset.timeout)
            usesService(service)
            dependsOn(project.rootProject.tasks.named("jmhPrepare"))
            argumentProviders.add { settings.jmhArgs(project) }
            onlyIf("a benchmark matches the include regex") {
                settings.selectedBenchmarks(project).isNotEmpty()
            }
            doFirst {
                service.get().ran += project.name
            }
        }
    }

    companion object {
        /** The compiled `jmh` classes directory, which holds `META-INF/BenchmarkList`. */
        fun classesDir(project: Project): File =
            project.extensions.getByType<SourceSetContainer>().getByName("jmh")
                .java.destinationDirectory.get().asFile
    }
}
