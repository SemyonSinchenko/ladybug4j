package io.github.semyonsinchenko.buildlogic

import java.io.File
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir

/**
 * `repeatTest` against a generated one-module project with a passing, a sometimes failing, and a
 * hanging test class. JUnit resolves from a flat directory of this build's verified jars, so the
 * test runs offline.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RepeatTestTest {

    private lateinit var projectDir: File

    @BeforeAll
    fun generateProject(@TempDir dir: File) {
        projectDir = dir
        val repo = File(System.getProperty("ladybug4j.repeatTestKitRepo")).absolutePath.replace("\\", "/")
        val jupiter = System.getProperty("ladybug4j.junitJupiterVersion")
        val launcher = System.getProperty("ladybug4j.junitLauncherVersion")
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            dependencyResolutionManagement {
                repositories { flatDir { dirs("$repo") } }
                versionCatalogs {
                    create("libs") {
                        library("junit-jupiter", "org.junit.jupiter:junit-jupiter:$jupiter")
                        library("junit-platform-launcher", "org.junit.platform:junit-platform-launcher:$launcher")
                    }
                }
            }
            rootProject.name = "repeat-testkit"
            include("alpha")
            """.trimIndent(),
        )
        val module = projectDir.resolve("alpha")
        module.mkdirs()
        // flatDir carries no metadata, so the transitive JUnit jars are added as files. The claim
        // directory lets the sometimes failing class count its repetitions across JVMs.
        module.resolve("build.gradle.kts").writeText(
            """
            plugins { id("ladybug4j.jvm") }
            dependencies { "testImplementation"(fileTree("$repo")) }
            tasks.named<Test>("test") {
                systemProperty("probe.claims", layout.buildDirectory.dir("claims").get().asFile.absolutePath)
            }
            """.trimIndent(),
        )
        writeTest(
            module,
            "PassingTest",
            """
            @Test
            void passes() {
              assertEquals(2, 1 + 1);
            }
            """,
        )
        // The first two repetitions to claim a number fail; the others pass.
        writeTest(
            module,
            "SometimesFailingTest",
            """
            @Test
            void failsTwice() throws Exception {
              Path claims = Path.of(System.getProperty("probe.claims"));
              Files.createDirectories(claims);
              int claim = 1;
              while (true) {
                try {
                  Files.createFile(claims.resolve("claim-" + claim));
                  break;
                } catch (FileAlreadyExistsException taken) {
                  claim++;
                }
              }
              assertTrue(claim > 2, "probe failure on claim " + claim);
            }
            """,
        )
        writeTest(
            module,
            "HangingTest",
            """
            @Test
            void hangs() throws Exception {
              Thread.sleep(600_000);
            }
            """,
        )
    }

    private fun writeTest(module: File, name: String, body: String) {
        val source = module.resolve("src/test/java/probe/$name.java")
        source.parentFile.mkdirs()
        source.writeText(
            """
            package probe;

            import static org.junit.jupiter.api.Assertions.assertEquals;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            import java.nio.file.FileAlreadyExistsException;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import org.junit.jupiter.api.Test;

            class $name {
            ${body.trimIndent()}
            }
            """.trimIndent(),
        )
    }

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(listOf(*arguments, "--offline", "--stacktrace"))

    private fun logs(): List<String> =
        projectDir.resolve("alpha/build/repeat-test").list()?.sorted() ?: emptyList()

    @Test
    fun everyRepetitionPassesInItsOwnJvm() {
        val result = runner(":alpha:repeatTest", "-PrepeatClass=probe.PassingTest", "-PrepeatCount=3").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":alpha:repeatTest")?.outcome)
        assertTrue(result.output.contains("repeatTest probe.PassingTest: 3 of 3 repetitions passed"), result.output)
        assertEquals(listOf("repetition-1.log", "repetition-2.log", "repetition-3.log"), logs())
    }

    @Test
    fun failedRepetitionsAreNamedWithTheirFirstFailure() {
        projectDir.resolve("alpha/build/claims").deleteRecursively()
        val result = runner(
            ":alpha:repeatTest",
            "-PrepeatClass=probe.SometimesFailingTest",
            "-PrepeatMethod=failsTwice",
            "-PrepeatCount=4",
            "-PrepeatParallel=2",
        ).buildAndFail()
        assertEquals(TaskOutcome.FAILED, result.task(":alpha:repeatTest")?.outcome)
        assertTrue(
            result.output.contains("repeatTest probe.SometimesFailingTest#failsTwice: 2 of 4 repetitions did not pass"),
            result.output,
        )
        val failed = Regex("repetition (\\d): failed").findAll(result.output).map { it.groupValues[1] }.toSet()
        assertEquals(2, failed.size, result.output)
        assertTrue(result.output.contains("probe failure on claim"), result.output)
        assertEquals(4, projectDir.resolve("alpha/build/claims").list()!!.size, "every repetition ran")
    }

    @Test
    fun aHungRepetitionIsKilledAndTheOthersStillRun() {
        val result = runner(
            ":alpha:repeatTest",
            "-PrepeatClass=probe.HangingTest",
            "-PrepeatCount=2",
            "-PrepeatParallel=1",
            "-PrepeatTimeout=5",
        ).buildAndFail()
        assertTrue(result.output.contains("2 of 2 repetitions did not pass"), result.output)
        assertTrue(result.output.contains("repetition 1: timed out"), result.output)
        assertTrue(result.output.contains("repetition 2: timed out"), result.output)
        assertTrue(result.output.contains("killed after 5 s"), result.output)
    }

    @Test
    fun aMethodMatchingNoTestFails() {
        val result = runner(
            ":alpha:repeatTest",
            "-PrepeatClass=probe.PassingTest",
            "-PrepeatMethod=noSuchMethod",
            "-PrepeatCount=1",
        ).buildAndFail()
        assertTrue(result.output.contains("1 of 1 repetitions did not pass"), result.output)
        assertTrue(result.output.contains("Could not find method with name [noSuchMethod]"), result.output)
    }

    @Test
    fun invalidSelectionsFailBeforeAnyJvm() {
        val cases = mapOf(
            listOf<String>() to "no test class selected",
            listOf("-PrepeatClass=probe.NoSuchTest") to ":alpha has no compiled test class probe.NoSuchTest",
            listOf("-PrepeatClass=probe.PassingTest", "-PrepeatCount=0") to "-PrepeatCount must be at least 1, was 0",
            listOf("-PrepeatClass=probe.PassingTest", "-PrepeatCount=many") to "-PrepeatCount must be an integer",
            listOf("-PrepeatClass=probe.PassingTest", "-PrepeatParallel=0") to "-PrepeatParallel must be at least 1",
        )
        for ((arguments, message) in cases) {
            projectDir.resolve("alpha/build/repeat-test").deleteRecursively()
            val result = runner(":alpha:repeatTest", *arguments.toTypedArray()).buildAndFail()
            assertTrue(result.output.contains(message), "$arguments: ${result.output}")
            assertTrue(result.output.contains("usage: -PrepeatClass=") || message.contains("integer"), result.output)
            assertFalse(projectDir.resolve("alpha/build/repeat-test").exists(), "$arguments started a JVM")
        }
    }

    @Test
    fun theGatesDoNotRunIt() {
        for (gate in listOf("check", "build", "test")) {
            val result = runner(gate, "--dry-run").build()
            assertTrue(result.output.contains(":alpha:test SKIPPED"), result.output)
            assertFalse(result.output.contains("repeatTest"), "$gate reaches repeatTest: ${result.output}")
            assertNull(result.task(":alpha:repeatTest"))
        }
    }
}
