package io.github.semyonsinchenko.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.component.AdhocComponentWithVariants
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register

/**
 * Publishes a runtime project as `io.github.semyonsinchenko:ladybug4j-<project>` with its module
 * jar, sources jar, POM and Gradle module metadata, or the `bom` platform, to the build-local
 * repository `build/repo` of the root project ([PUBLISHED_REPOSITORY_DIRECTORY]). Test fixtures
 * stay unpublished. Dependency versions are published as resolved, so the published metadata names
 * the locked versions the build tested. The configuration-wide exclusions of `LadybugJvmPlugin`
 * are published with them.
 */
class PublishPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.plugins.apply("maven-publish")
        project.extensions.configure<PublishingExtension> {
            repositories.maven {
                name = "build"
                url = project.uri(project.rootProject.layout.buildDirectory.dir(PUBLISHED_REPOSITORY_DIRECTORY))
            }
            publications.register<MavenPublication>("maven") {
                artifactId = "ladybug4j-${project.name}"
                pom {
                    name.set("ladybug4j-${project.name}")
                    description.set(project.description ?: "Ladybug4j ${project.name} module")
                    licenses {
                        // Dual-licensed: the user may choose either license.
                        license {
                            name.set("Apache-2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0")
                        }
                        license {
                            name.set("WTFPL")
                            url.set("http://www.wtfpl.net/about/")
                        }
                    }
                }
            }
        }
        project.plugins.withId("java") {
            project.extensions.configure<JavaPluginExtension> { withSourcesJar() }
            // Generated sources (kernel bodies, interpreter kernels, block unpackers) are source
            // directories built by tasks that compileJava depends on explicitly; the sources jar
            // carries them too, so it waits for the same tasks.
            project.tasks.named("sourcesJar") {
                dependsOn(project.tasks.named("compileJava").map { compile -> compile.dependsOn.toList() })
            }
            val component = project.components.getByName("java") as AdhocComponentWithVariants
            project.plugins.withId("java-test-fixtures") {
                for (variant in listOf("testFixturesApiElements", "testFixturesRuntimeElements")) {
                    component.withVariantsFromConfiguration(project.configurations.getByName(variant)) { skip() }
                }
            }
            project.extensions.configure<PublishingExtension> {
                publications.named("maven", MavenPublication::class.java) {
                    from(component)
                    versionMapping {
                        usage("java-api") { fromResolutionOf("runtimeClasspath") }
                        usage("java-runtime") { fromResolutionResult() }
                    }
                }
            }
        }
        project.plugins.withId("java-platform") {
            project.extensions.configure<PublishingExtension> {
                publications.named("maven", MavenPublication::class.java) {
                    from(project.components.getByName("javaPlatform"))
                }
            }
        }
    }
}

/** The repository the runtime projects publish to, relative to the root build directory. */
const val PUBLISHED_REPOSITORY_DIRECTORY = "repo"
