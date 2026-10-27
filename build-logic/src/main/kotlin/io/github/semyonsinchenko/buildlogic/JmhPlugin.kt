package io.github.semyonsinchenko.buildlogic

import java.time.Duration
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
 * classes, the pinned JMH annotation processor, and one bounded `jmhSmoke` task. The smoke options
 * are fixed so local runs stay within minutes and report time and allocation per operation; full
 * benchmark campaigns are maintainer-only. `jmhSmoke` is deliberately not part of `check`, but
 * `check` compiles the `jmh` sources so a benchmark cannot silently stop compiling.
 *
 * Select cases with `-Pjmh.include=<regex>`.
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

        project.tasks.register<JavaExec>("jmhSmoke") {
            group = "benchmark"
            description = "Runs the focused JMH cases at bounded smoke scope (not part of check)."
            classpath = jmh.runtimeClasspath
            mainClass.set("org.openjdk.jmh.Main")
            // Smoke scope: one fork, two 1 s warmups, three 1 s measurements, GC profiler.
            args("-f", "1", "-wi", "2", "-w", "1s", "-i", "3", "-r", "1s", "-prof", "gc")
            args("-foe", "true", "-rf", "json")
            args("-rff", project.layout.buildDirectory.file("jmh/smoke.json").get().asFile.path)
            val include = project.findProperty("jmh.include")?.toString()
            if (include != null) {
                args(include)
            }
            jvmArgs("--enable-native-access=ALL-UNNAMED")
            timeout.set(Duration.ofMinutes(20))
            doFirst {
                project.layout.buildDirectory.dir("jmh").get().asFile.mkdirs()
            }
        }
    }
}
