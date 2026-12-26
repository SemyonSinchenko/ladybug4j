import java.time.Duration

plugins {
    `kotlin-dsl`
}

dependencyLocking {
    lockAllConfigurations()
}

gradlePlugin {
    plugins {
        create("ladybug4jLocking") {
            id = "ladybug4j.locking"
            implementationClass = "io.github.semyonsinchenko.buildlogic.DependencyLockingPlugin"
        }
        create("ladybug4jJvm") {
            id = "ladybug4j.jvm"
            implementationClass = "io.github.semyonsinchenko.buildlogic.LadybugJvmPlugin"
        }
        create("ladybug4jJmh") {
            id = "ladybug4j.jmh"
            implementationClass = "io.github.semyonsinchenko.buildlogic.JmhPlugin"
        }
        create("ladybug4jJmhRoot") {
            id = "ladybug4j.jmh-root"
            implementationClass = "io.github.semyonsinchenko.buildlogic.JmhRootPlugin"
        }
        create("ladybug4jPublish") {
            id = "ladybug4j.publish"
            implementationClass = "io.github.semyonsinchenko.buildlogic.PublishPlugin"
        }
        create("ladybug4jIncubatorVector") {
            id = "ladybug4j.incubator-vector"
            implementationClass = "io.github.semyonsinchenko.buildlogic.IncubatorVectorPlugin"
        }
    }
}

// The JMH jars the TestKit projects resolve from a flat directory, so the test runs offline with
// the verified, locked artifacts of this build.
val jmhTestKitJars: Configuration by configurations.creating {
    isCanBeConsumed = false
}

// The JUnit jars a TestKit project runs its repeated tests with, resolved offline like the JMH jars.
val repeatTestKitJars: Configuration by configurations.creating {
    isCanBeConsumed = false
}

dependencies {
    // RepeatLauncher runs on each module's test runtime classpath, which always carries the launcher.
    compileOnly(libs.junit.platform.launcher)
    testImplementation(gradleTestKit())
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    jmhTestKitJars(libs.jmh.core)
    jmhTestKitJars(libs.jmh.generator.annprocess)
    repeatTestKitJars(libs.junit.jupiter)
    repeatTestKitJars(libs.junit.platform.launcher)
}

// The one committed harness configuration; JmhPreset reads the JMH preset sizes from this copy on
// the plugin classpath, so a TestKit project without the repository tree sees the same presets.
tasks.processResources {
    from(layout.projectDirectory.file("../benchmark/harness/harness-config.json")) {
        into("io/github/semyonsinchenko/buildlogic")
    }
}

val jmhTestKitRepo = tasks.register<Sync>("jmhTestKitRepo") {
    from(jmhTestKitJars)
    into(layout.buildDirectory.dir("jmh-testkit-repo"))
}

val repeatTestKitRepo = tasks.register<Sync>("repeatTestKitRepo") {
    from(repeatTestKitJars)
    into(layout.buildDirectory.dir("repeat-testkit-repo"))
}

tasks.test {
    useJUnitPlatform()
    timeout.set(Duration.ofMinutes(5))
    dependsOn(jmhTestKitRepo)
    inputs.files(jmhTestKitJars).withPropertyName("jmhTestKitJars")
    systemProperty("ladybug4j.jmhTestKitRepo", jmhTestKitRepo.get().destinationDir.absolutePath)
    systemProperty("ladybug4j.jmhVersion", libs.versions.jmh.get())
    dependsOn(repeatTestKitRepo)
    inputs.files(repeatTestKitJars).withPropertyName("repeatTestKitJars")
    systemProperty("ladybug4j.repeatTestKitRepo", repeatTestKitRepo.get().destinationDir.absolutePath)
    systemProperty("ladybug4j.junitJupiterVersion", libs.versions.junit.jupiter.get())
    systemProperty("ladybug4j.junitLauncherVersion", libs.versions.junit.platform.launcher.get())
}
