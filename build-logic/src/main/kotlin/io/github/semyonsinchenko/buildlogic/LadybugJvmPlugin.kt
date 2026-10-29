package io.github.semyonsinchenko.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.getByType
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
    }
}
