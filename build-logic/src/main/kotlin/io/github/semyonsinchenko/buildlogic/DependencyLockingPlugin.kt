package io.github.semyonsinchenko.buildlogic

import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * Locks every configuration of the project so repeated resolutions produce
 * identical artifacts. Lockfiles (gradle.lockfile) are committed; regenerate
 * them only through the documented bootstrap command.
 */
class DependencyLockingPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.dependencyLocking {
            lockAllConfigurations()
        }
    }
}
