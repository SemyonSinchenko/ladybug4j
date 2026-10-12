package io.github.semyonsinchenko.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.withType

/**
 * Applies the jdk.incubator.vector module consistently to compilation, tests,
 * and any JavaExec launch in this project. Production start scripts embed the
 * same flags so tested and shipped module configurations cannot diverge.
 */
class IncubatorVectorPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val flags = listOf("--add-modules", "jdk.incubator.vector")

        project.tasks.withType<JavaCompile>().configureEach {
            options.compilerArgs.addAll(flags)
        }
        project.tasks.withType<Test>().configureEach {
            jvmArgs(flags)
        }
        project.tasks.withType<JavaExec>().configureEach {
            jvmArgs(flags)
        }
    }
}
