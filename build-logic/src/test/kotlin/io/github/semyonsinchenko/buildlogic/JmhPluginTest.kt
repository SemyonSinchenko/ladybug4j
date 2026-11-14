package io.github.semyonsinchenko.buildlogic

import groovy.json.JsonSlurper
import java.io.File
import java.nio.file.Files
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir

/**
 * The `jmh` entry point against a generated two-module project (`alpha` and `beta`, one trivial
 * benchmark each) under the real `smoke` preset. Only the selection test starts benchmark JVMs; the
 * other cases fail before any `jmhRun` executes. JMH resolves from a flat directory of this build's
 * verified jars, so the test runs offline.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JmhPluginTest {

    private lateinit var projectDir: File

    @BeforeAll
    fun generateProject(@TempDir dir: File) {
        projectDir = dir
        val repo = File(System.getProperty("ladybug4j.jmhTestKitRepo")).absolutePath.replace("\\", "/")
        val jmh = System.getProperty("ladybug4j.jmhVersion")
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            dependencyResolutionManagement {
                repositories { flatDir { dirs("$repo") } }
                versionCatalogs {
                    create("libs") {
                        library("jmh-core", "org.openjdk.jmh:jmh-core:$jmh")
                        library("jmh-generator-annprocess", "org.openjdk.jmh:jmh-generator-annprocess:$jmh")
                    }
                }
            }
            rootProject.name = "jmh-testkit"
            include("alpha", "beta")
            """.trimIndent(),
        )
        projectDir.resolve("build.gradle.kts").writeText("plugins { id(\"ladybug4j.jmh-root\") }\n")
        for (module in listOf("alpha", "beta")) {
            val dir = projectDir.resolve(module)
            dir.mkdirs()
            // flatDir carries no metadata, so the transitive JMH jars are added as files.
            dir.resolve("build.gradle.kts").writeText(
                """
                plugins { id("ladybug4j.jmh") }
                dependencies {
                    "jmhImplementation"(fileTree("$repo"))
                    "jmhAnnotationProcessor"(fileTree("$repo"))
                }
                """.trimIndent(),
            )
            val className = module.replaceFirstChar { it.uppercase() } + "Benchmark"
            val source = dir.resolve("src/jmh/java/probe/$className.java")
            source.parentFile.mkdirs()
            source.writeText(
                """
                package probe;

                import org.openjdk.jmh.annotations.Benchmark;
                import org.openjdk.jmh.annotations.Scope;
                import org.openjdk.jmh.annotations.State;

                @State(Scope.Thread)
                public class $className {
                  private int value = 41;

                  @Benchmark
                  public int answer() {
                    return value + 1;
                  }
                }
                """.trimIndent(),
            )
        }
    }

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(listOf(*arguments, "--offline", "--stacktrace"))

    private fun runDirs(): List<File> =
        projectDir.resolve("build/perf").listFiles { file -> file.isDirectory }?.sortedBy { it.name } ?: emptyList()

    @Test
    fun unknownPresetFailsBeforeAnyBenchmarkJvm() {
        val result = runner("jmh", "-Ppreset=quick").buildAndFail()
        assertTrue(result.output.contains("unknown JMH preset 'quick'"), result.output)
        assertTrue(result.output.contains("allowed presets: smoke, full, grid"), result.output)
        assertNull(result.task(":alpha:jmhRun"))
        assertNull(result.task(":beta:jmhRun"))
    }

    @Test
    fun includeMatchingNothingFailsNamingTheRegex() {
        val before = runDirs()
        val result = runner("jmh", "-Pinclude=NoSuchBenchmark").buildAndFail()
        assertTrue(result.output.contains("no JMH benchmark matches -Pinclude=NoSuchBenchmark"), result.output)
        assertEquals(TaskOutcome.FAILED, result.task(":jmhPrepare")?.outcome)
        assertNull(result.task(":alpha:jmhRun"))
        assertNull(result.task(":beta:jmhRun"))
        assertEquals(before, runDirs(), "no result directory may be created")
    }

    @Test
    fun smokeRunsSelectedModulesOnlyAndKeepsEarlierResults() {
        val before = runDirs().toSet()
        val first = runner("jmh", "-Pinclude=AlphaBenchmark", "--parallel").build()
        assertEquals(TaskOutcome.SUCCESS, first.task(":alpha:jmhRun")?.outcome)
        assertEquals(TaskOutcome.SKIPPED, first.task(":beta:jmhRun")?.outcome)
        val firstDir = (runDirs().toSet() - before).single()
        assertTrue(firstDir.name.matches(Regex("""\d{8}-\d{6}-jmh(-\d+)?""")), firstDir.name)
        assertFalse(firstDir.resolve("beta.json").exists())

        @Suppress("UNCHECKED_CAST")
        val results = JsonSlurper().parse(firstDir.resolve("alpha.json")) as List<Map<String, Any?>>
        val benchmark = results.single()
        assertEquals("probe.AlphaBenchmark.answer", benchmark["benchmark"])
        assertEquals(1, benchmark["forks"])
        assertEquals(2, benchmark["warmupIterations"])
        assertEquals("1 s", benchmark["warmupTime"])
        assertEquals(3, benchmark["measurementIterations"])
        assertEquals("1 s", benchmark["measurementTime"])
        @Suppress("UNCHECKED_CAST")
        val secondary = benchmark["secondaryMetrics"] as Map<String, Any?>
        assertTrue(secondary.containsKey("gc.alloc.rate.norm"), secondary.keys.toString())

        @Suppress("UNCHECKED_CAST")
        val record = JsonSlurper().parse(firstDir.resolve("run.json")) as Map<String, Any?>
        assertEquals("smoke", record["preset"])
        assertEquals("AlphaBenchmark", record["include"])
        assertEquals(false, record["jfr"])
        assertEquals(JmhPreset.SMOKE.options(), record["jmhOptions"])
        @Suppress("UNCHECKED_CAST")
        val jdk = record["jdk"] as Map<String, Any?>
        assertTrue((jdk["vendor"] as String).isNotBlank())
        assertTrue((jdk["version"] as String).isNotBlank())
        @Suppress("UNCHECKED_CAST")
        val cpu = record["cpu"] as Map<String, Any?>
        assertTrue((cpu["model"] as String).isNotBlank())
        assertTrue((cpu["logicalCount"] as Int) > 0)
        @Suppress("UNCHECKED_CAST")
        val os = record["os"] as Map<String, Any?>
        assertTrue(os.keys.containsAll(listOf("name", "version", "arch")))
        assertTrue((record["startTime"] as String).isNotBlank())
        @Suppress("UNCHECKED_CAST")
        val modules = record["modules"] as Map<String, Map<String, Any?>>
        assertEquals(setOf("alpha"), modules.keys)
        assertEquals(listOf("probe.AlphaBenchmark.answer"), modules.getValue("alpha")["benchmarks"])
        assertTrue((modules.getValue("alpha")["jvmFlags"] as List<*>).contains("--enable-native-access=ALL-UNNAMED"))
        assertTrue((modules.getValue("alpha")["jmhArgs"] as List<*>).contains("-rff"))
        assertEquals(listOf("beta"), record["skippedModules"])

        val snapshot = firstDir.listFiles()!!.sortedBy { it.name }.map { it.name to Files.readAllBytes(it.toPath()) }
        runner("jmh", "-Pinclude=AlphaBenchmark").build()
        val dirs = runDirs().toSet() - before
        assertEquals(2, dirs.size, "each run keeps its own directory: $dirs")
        val after = firstDir.listFiles()!!.sortedBy { it.name }.map { it.name to Files.readAllBytes(it.toPath()) }
        assertEquals(snapshot.map { it.first }, after.map { it.first })
        for (i in snapshot.indices) {
            assertArrayEquals(snapshot[i].second, after[i].second, "first run's ${snapshot[i].first} changed")
        }
    }
}
