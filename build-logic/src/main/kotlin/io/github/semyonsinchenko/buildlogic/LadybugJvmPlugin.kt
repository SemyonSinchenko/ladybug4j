package io.github.semyonsinchenko.buildlogic

import java.io.File
import java.time.Duration
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.ClasspathNormalizer
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.process.CommandLineArgumentProvider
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
        // java-library: a dependency whose module the module-info `requires transitive` is declared
        // `api`, so the published metadata puts it on consumers' compile classpath too.
        project.plugins.apply("java-library")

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

        // Main sources are a named module (module-info.java). Every compile dependency goes on the
        // module path: a jar without a module name, such as flatbuffers-java, then becomes an
        // automatic module, which Gradle's inference would leave on the class path, where a named
        // module cannot read it. Tests and other source sets compile and run on the class path.
        project.tasks.named<JavaCompile>("compileJava") {
            modularity.inferModulePath.set(false)
            val modulePath = project.files(classpath)
            inputs.files(modulePath).withPropertyName("modulePath").withNormalizer(ClasspathNormalizer::class.java)
            options.compilerArgumentProviders.add(CommandLineArgumentProvider { listOf("--module-path", modulePath.asPath) })
            classpath = project.files()
        }

        project.tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            jvmArgs("--enable-native-access=ALL-UNNAMED")
            // A module may lower or raise it; no test task runs unbounded.
            timeout.convention(Duration.ofMinutes(DEFAULT_TEST_TIMEOUT_MINUTES))
        }
        project.tasks.named<Test>("test") {
            useJUnitPlatform { excludeTags(ALLOCATION_TAG, GC_TAG, SLOW_TAG) }
        }

        registerTaggedTests(project)
        registerCapacityTest(project)
        registerRepeatTest(project)
    }

    /**
     * `capacityTest` runs the module's `test` suite with the execution vector capacity set to
     * `-PvectorCapacity=<rows>` through the `ladybug4j.vectorCapacity` system property, which the
     * execution options read for their default. It copies the `test` task's
     * configuration like `allocationTest` does, and no gate depends on it: `make capacity-test`
     * runs it at 1 024 and 16 384 rows for the modules whose behaviour depends on the capacity.
     */
    private fun registerCapacityTest(project: Project) {
        val capacity = project.providers.gradleProperty("vectorCapacity")
        val capacityTest = project.tasks.register<Test>("capacityTest") {
            group = "verification"
            description = "Runs the module tests at the vector capacity -PvectorCapacity=<rows>."
            useJUnitPlatform { excludeTags(ALLOCATION_TAG, GC_TAG) }
            inputs.property("vectorCapacity", capacity.orElse(""))
            doFirst {
                if (!capacity.isPresent) {
                    throw GradleException("capacityTest needs -PvectorCapacity=<rows>")
                }
            }
        }
        project.afterEvaluate {
            val test = project.tasks.named<Test>("test").get()
            capacityTest.configure {
                testClassesDirs = test.testClassesDirs
                classpath = test.classpath
                jvmArgs(test.jvmArgs ?: emptyList<String>())
                jvmArgumentProviders.addAll(test.jvmArgumentProviders)
                systemProperties(test.systemProperties)
                if (capacity.isPresent) systemProperty(VECTOR_CAPACITY_PROPERTY, capacity.get().trim())
                environment(test.environment)
                workingDir = test.workingDir
                maxParallelForks = test.maxParallelForks
                inputs.files(test.inputs.files)
                dependsOn(test.dependsOn.filter { it !is Test })
                if (test.timeout.isPresent) timeout.set(test.timeout)
            }
        }
    }

    /**
     * `allocationTest` runs the tests tagged [ALLOCATION_TAG] after the module's `test` task, one
     * test JVM at a time across the whole build, so no two allocation tests compete for the CPU
     * while the measured code is compiled. `slowTest` runs the tests tagged [SLOW_TAG] with the
     * module's fork count. `slowCheck` is `check` plus both; `check` reaches neither. `gcTest` runs
     * the tests tagged [GC_TAG], which need the garbage collector to clear a reference; no gate
     * reaches it. All three copy the classpath, JVM arguments, system properties, environment,
     * inputs and dependencies of the module's `test` task once the module is evaluated.
     */
    private fun registerTaggedTests(project: Project) {
        val serial = project.gradle.sharedServices.registerIfAbsent(
            "serialAllocationTests", SerialTestService::class.java,
        ) { maxParallelUsages.set(1) }
        val allocationTest = project.tasks.register<Test>("allocationTest") {
            group = "verification"
            description = "Runs the allocation-budget tests serially, after the module tests."
            useJUnitPlatform { includeTags(ALLOCATION_TAG) }
            maxParallelForks = 1
            usesService(serial)
            failOnNoDiscoveredTests.set(false)
            // After this module's tests, not after every module's: waiting for the longest module's
            // tests would add the whole serial run to the build's wall time.
            mustRunAfter(project.tasks.named("test"))
        }
        val gcTest = project.tasks.register<Test>("gcTest") {
            group = "verification"
            description = "Runs the tests that need a garbage collection to clear a reference."
            useJUnitPlatform { includeTags(GC_TAG) }
            failOnNoDiscoveredTests.set(false)
        }
        val slowTest = project.tasks.register<Test>("slowTest") {
            group = "verification"
            description = "Runs the slow tests (seeded differentials, spill volume, JIT stability)."
            useJUnitPlatform { includeTags(SLOW_TAG) }
            failOnNoDiscoveredTests.set(false)
            mustRunAfter(project.tasks.named("test"))
        }
        project.tasks.register("slowCheck") {
            group = "verification"
            description = "Runs check, the slow tests, and the allocation-budget tests."
            dependsOn("check", slowTest, allocationTest)
        }
        project.afterEvaluate {
            val test = project.tasks.named<Test>("test").get()
            slowTest.configure { maxParallelForks = test.maxParallelForks }
            for (tagged in listOf(allocationTest, gcTest, slowTest)) {
                tagged.configure {
                    testClassesDirs = test.testClassesDirs
                    classpath = test.classpath
                    jvmArgs(test.jvmArgs ?: emptyList<String>())
                    jvmArgumentProviders.addAll(test.jvmArgumentProviders)
                    systemProperties(test.systemProperties)
                    environment(test.environment)
                    workingDir = test.workingDir
                    inputs.files(test.inputs.files)
                    dependsOn(test.dependsOn.filter { it !is Test })
                    if (test.timeout.isPresent) timeout.set(test.timeout)
                }
            }
        }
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

/** The JUnit tag of allocation-budget tests, which run only in `allocationTest`. */
const val ALLOCATION_TAG = "allocation"

/** The JUnit tag of tests that need the garbage collector, which run only in `gcTest`. */
const val GC_TAG = "gc"

/** The JUnit tag of slow tests, which run only in `slowTest` (part of `slowCheck`, not of `check`). */
const val SLOW_TAG = "slow"

/** The system property of the execution vector capacity's default, read by `ExecutionOptions`. */
const val VECTOR_CAPACITY_PROPERTY = "ladybug4j.vectorCapacity"

/** The timeout of a test task that does not set its own. */
const val DEFAULT_TEST_TIMEOUT_MINUTES = 20L

/** Holds no state: its single usage slot serializes the allocation-test tasks of every module. */
abstract class SerialTestService : BuildService<BuildServiceParameters.None>
