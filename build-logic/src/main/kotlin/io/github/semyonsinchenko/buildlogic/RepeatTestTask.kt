package io.github.semyonsinchenko.buildlogic

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Runs one test class, or one method of it, [count] times, each repetition in a fresh JVM with
 * the module's test classpath, JVM arguments, system properties, environment, and working
 * directory. [parallel] repetitions run at once to load the machine; each is killed after
 * [timeoutSeconds]. Fails listing every failed or timed-out repetition. Not reachable from
 * `check`, `build`, `test`, or `integrationTest`.
 */
@DisableCachingByDefault(because = "repetitions measure the machine, not cacheable outputs")
abstract class RepeatTestTask : DefaultTask() {

    @get:Input
    @get:Optional
    abstract val testClass: Property<String>

    @get:Input
    @get:Optional
    abstract val testMethod: Property<String>

    @get:Input
    abstract val count: Property<Int>

    @get:Input
    abstract val parallel: Property<Int>

    @get:Input
    abstract val timeoutSeconds: Property<Long>

    @get:Input
    abstract val extraJvmArgs: ListProperty<String>

    @get:Input
    abstract val javaExecutable: Property<String>

    @get:Input
    abstract val jvmArgs: ListProperty<String>

    @get:Input
    abstract val environment: MapProperty<String, String>

    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    /** The compiled test classes, used to reject a class the module does not contain. */
    @get:Classpath
    abstract val testClassesDirs: ConfigurableFileCollection

    /** Where RepeatLauncher's class lives: build-logic's own classes or jar. */
    @get:Classpath
    abstract val launcherClasspath: ConfigurableFileCollection

    @get:Internal
    abstract val modulePath: Property<String>

    @get:Internal
    abstract val workingDir: DirectoryProperty

    @get:Internal
    abstract val logDir: DirectoryProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun repeat() {
        val className = validate()
        val method = testMethod.orNull
        val selection = if (method == null) className else "$className#$method"
        val logs = logDir.get().asFile
        logs.deleteRecursively()
        logs.mkdirs()
        val command = mutableListOf(javaExecutable.get())
        command += jvmArgs.get()
        command += extraJvmArgs.get()
        command += listOf("-cp", (launcherClasspath.files + classpath.files).joinToString(File.pathSeparator))
        command += RepeatLauncher::class.java.name
        command += className
        if (method != null) {
            command += method
        }

        val total = count.get()
        val pool = Executors.newFixedThreadPool(parallel.get().coerceAtMost(total))
        val outcomes = try {
            val futures = (1..total).map { repetition ->
                pool.submit(Callable { runOne(repetition, command, logs) })
            }
            // Each repetition is bounded by its own timeout; the margin covers a kill that is slow
            // to be reaped.
            futures.map { it.get(timeoutSeconds.get() + 60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        val bad = outcomes.filter { it.status != Status.PASSED }
        logger.lifecycle("repeatTest $selection: ${total - bad.size} of $total repetitions passed (parallel ${parallel.get()})")
        if (bad.isEmpty()) {
            return
        }
        val report = StringBuilder("repeatTest $selection: ${bad.size} of $total repetitions did not pass\n")
        for (outcome in bad) {
            report.append("  repetition ${outcome.repetition}: ${outcome.status.label} (log ${outcome.log})\n")
            for (line in outcome.firstFailure) {
                report.append("    ").append(line).append('\n')
            }
        }
        throw GradleException(report.toString())
    }

    private fun validate(): String {
        val usage = "usage: -PrepeatClass=<fully qualified test class> [-PrepeatMethod=<name>] " +
            "[-PrepeatCount=<n>] [-PrepeatParallel=<n>] [-PrepeatTimeout=<seconds>] [-PrepeatJvmArgs=<args>]"
        val className = testClass.orNull?.takeIf { it.isNotBlank() }
            ?: throw GradleException("no test class selected; $usage")
        if (count.get() < 1) {
            throw GradleException("-PrepeatCount must be at least 1, was ${count.get()}; $usage")
        }
        if (parallel.get() < 1) {
            throw GradleException("-PrepeatParallel must be at least 1, was ${parallel.get()}; $usage")
        }
        if (timeoutSeconds.get() < 1) {
            throw GradleException("-PrepeatTimeout must be at least 1 second, was ${timeoutSeconds.get()}; $usage")
        }
        val classFile = className.replace('.', '/') + ".class"
        if (testClassesDirs.files.none { it.resolve(classFile).isFile }) {
            throw GradleException("${modulePath.get()} has no compiled test class $className; $usage")
        }
        return className
    }

    private fun runOne(repetition: Int, command: List<String>, logs: File): Outcome {
        val log = logs.resolve("repetition-$repetition.log")
        val builder = ProcessBuilder(command)
            .directory(workingDir.get().asFile)
            .redirectErrorStream(true)
            .redirectOutput(log)
        builder.environment().putAll(environment.get())
        val process = builder.start()
        if (!process.waitFor(timeoutSeconds.get(), TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(30, TimeUnit.SECONDS)
            return Outcome(repetition, Status.TIMED_OUT, log, listOf("killed after ${timeoutSeconds.get()} s"))
        }
        val status = when (process.exitValue()) {
            RepeatLauncher.PASSED -> Status.PASSED
            RepeatLauncher.NO_TESTS -> Status.NO_TESTS
            else -> Status.FAILED
        }
        return Outcome(repetition, status, log, if (status == Status.PASSED) emptyList() else firstFailure(log))
    }

    /** The first failure's header and the top of its stack trace, or the log's tail without one. */
    private fun firstFailure(log: File): List<String> {
        val lines = log.readLines()
        val start = lines.indexOfFirst { it.startsWith(RepeatLauncher.FIRST_FAILURE) }
        return if (start >= 0) lines.drop(start).take(12) else lines.takeLast(12)
    }

    private enum class Status(val label: String) {
        PASSED("passed"),
        FAILED("failed"),
        NO_TESTS("no test matched the selection"),
        TIMED_OUT("timed out"),
    }

    private data class Outcome(val repetition: Int, val status: Status, val log: File, val firstFailure: List<String>)
}
