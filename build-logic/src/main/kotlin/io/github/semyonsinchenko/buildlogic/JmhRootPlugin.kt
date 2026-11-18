package io.github.semyonsinchenko.buildlogic

import groovy.json.JsonOutput
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.JavaExec
import org.gradle.kotlin.dsl.registerIfAbsent

/**
 * The single JMH entry point: `./gradlew jmh [-Ppreset=smoke|full] [-Pinclude=<regex>] [-Pjfr=true]`.
 *
 * The root resolves the preset, include regex, and JFR flag once; an unknown preset or an invalid
 * regex fails at configuration time, so no benchmark JVM starts. `jmhPrepare` selects the matching
 * benchmarks of every module from the compiled `META-INF/BenchmarkList`, fails naming the regex when
 * nothing matches, creates `build/perf/<yyyyMMdd-HHmmss>-jmh/` (UTC, never reusing a directory), and
 * writes `run.json`. Each module's `jmhRun` (see [JmhPlugin]) then runs only when it has a match,
 * one at a time through a build service with a single usage slot, so `--parallel` cannot overlap
 * benchmark JVMs. `jmh` depends on every `jmhRun` and fails if none ran.
 */
class JmhRootPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        require(project == project.rootProject) { "ladybug4j.jmh-root applies to the root project only" }
        val settings = JmhRunSettings.resolve(project)
        project.extensions.add("jmhRunSettings", settings)
        project.gradle.sharedServices.registerIfAbsent(JmhRunService.NAME, JmhRunService::class) {
            maxParallelUsages.set(1)
        }

        val prepare = project.tasks.register("jmhPrepare") {
            description = "Selects the JMH benchmarks and writes the run record (part of `jmh`)."
            dependsOn(project.provider { jmhModules(project).map { it.tasks.named("jmhClasses") } })
            doLast {
                val modules = jmhModules(project)
                val selected = modules.associate { it.name to settings.selectedBenchmarks(it) }
                if (selected.values.all { it.isEmpty() }) {
                    throw GradleException(
                        "no JMH benchmark matches -Pinclude=${settings.include} in any of " +
                            modules.joinToString(", ") { it.name },
                    )
                }
                val dir = settings.runDir()
                File(dir, "run.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(runRecord(settings, modules, selected))) + "\n")
                logger.lifecycle("JMH results: $dir")
            }
        }

        project.tasks.register("jmh") {
            group = "benchmark"
            description = "Runs the JMH benchmarks of every module with a preset (-Ppreset, -Pinclude, -Pjfr)."
            dependsOn(prepare)
            dependsOn(project.provider { jmhModules(project).map { it.tasks.named("jmhRun") } })
            doLast {
                val ran = JmhRunService.ran(project)
                if (ran.isEmpty()) {
                    throw GradleException("no JMH module ran for -Pinclude=${settings.include}")
                }
                logger.lifecycle("JMH ran ${ran.sorted()}; results in ${settings.runDir()}")
            }
        }
    }

    private fun runRecord(
        settings: JmhRunSettings,
        modules: List<Project>,
        selected: Map<String, List<String>>,
    ): Map<String, Any?> {
        val launchers = modules.map { (it.tasks.getByName("jmhRun") as JavaExec).javaLauncher.get().metadata }
        val jdk = launchers.first()
        return linkedMapOf(
            "preset" to settings.preset.presetName,
            "include" to settings.include,
            "jfr" to settings.jfr,
            "jmhOptions" to settings.preset.options(),
            "jdk" to linkedMapOf(
                "vendor" to jdk.vendor,
                "version" to jdk.javaRuntimeVersion,
                "vmVersion" to jdk.jvmVersion,
                "languageVersion" to jdk.languageVersion.asInt(),
            ),
            "cpu" to linkedMapOf(
                "model" to cpuModel(),
                "logicalCount" to Runtime.getRuntime().availableProcessors(),
            ),
            "os" to linkedMapOf(
                "name" to System.getProperty("os.name"),
                "version" to System.getProperty("os.version"),
                "arch" to System.getProperty("os.arch"),
            ),
            "startTime" to settings.startTime.toString(),
            "modules" to modules.filter { selected.getValue(it.name).isNotEmpty() }.associate { module ->
                val run = module.tasks.getByName("jmhRun") as JavaExec
                module.name to linkedMapOf(
                    "benchmarks" to selected.getValue(module.name),
                    "jmhArgs" to settings.jmhArgs(module),
                    "jvmFlags" to run.allJvmArgs,
                    "result" to "${module.name}.json",
                )
            },
            "skippedModules" to modules.filter { selected.getValue(it.name).isEmpty() }.map { it.name },
        )
    }

    private fun cpuModel(): String {
        val cpuinfo = File("/proc/cpuinfo")
        return try {
            cpuinfo.useLines { lines ->
                lines.firstOrNull { it.startsWith("model name") }?.substringAfter(':')?.trim()
            } ?: "unknown"
        } catch (unreadable: java.io.IOException) {
            "unknown"
        }
    }

    companion object {
        /** The subprojects with a JMH source set, in path order. */
        fun jmhModules(root: Project): List<Project> =
            root.subprojects.filter { it.pluginManager.hasPlugin("ladybug4j.jmh") }.sortedBy { it.path }
    }
}

/** The resolved `jmh` invocation: preset, include regex, JFR flag, and the lazily created run directory. */
class JmhRunSettings private constructor(
    private val root: Project,
    val preset: JmhPreset,
    val include: String?,
    val jfr: Boolean,
    /** JMH parameter overrides from `-Pparams=name=a,b;other=c`, each passed as `-p name=a,b`. */
    val params: List<String>,
    /** Extra benchmark JVM options from `-PjvmArgsAppend=...`, passed as `-jvmArgsAppend`. */
    val jvmArgsAppend: String?,
    /** An extra JMH profiler from `-Pprof=name:options` (for example `perfasm`), passed as `-prof`. */
    val profiler: String?,
) {
    val startTime: Instant = Instant.now()
    private val includePattern: Pattern? = include?.let { Pattern.compile(it) }
    private var runDir: File? = null

    /** The JFR settings overlay; combined with the JDK `default` settings for every recording. */
    val jfrSettings: File = root.file("benchmark/perf/ladybug4j.jfc")

    /** The run's result directory, created on first use; an existing directory is never reused. */
    @Synchronized
    fun runDir(): File {
        runDir?.let { return it }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(startTime)
        val perf = root.layout.buildDirectory.dir("perf").get().asFile
        perf.mkdirs()
        var candidate = File(perf, "$stamp-jmh")
        var suffix = 2
        while (!candidate.mkdir()) {
            candidate = File(perf, "$stamp-jmh-$suffix")
            suffix++
        }
        runDir = candidate
        return candidate
    }

    /** The benchmarks of [module] the include regex selects (JMH `find` semantics); all without one. */
    fun selectedBenchmarks(module: Project): List<String> {
        val list = File(JmhPlugin.classesDir(module), "META-INF/BenchmarkList")
        if (!list.isFile) {
            return emptyList()
        }
        return BenchmarkList.names(list).filter { includePattern == null || includePattern.matcher(it).find() }
    }

    /** The exact JMH arguments of [module]'s run. */
    fun jmhArgs(module: Project): List<String> {
        val args = ArrayList(preset.options())
        args += listOf("-rff", File(runDir(), "${module.name}.json").path)
        if (jfr) {
            val path = jfrSettings.absolutePath
            // jcmd splits its command on whitespace, which turns this one JMH value into two
            // JFR.start `settings` parameters: the JDK default plus the Ladybug4j overlay.
            args += listOf("-prof", "jfr:dir=${File(runDir(), "jfr").path};configName=default settings=$path")
        }
        for (param in params) {
            args += listOf("-p", param)
        }
        if (jvmArgsAppend != null) {
            args += listOf("-jvmArgsAppend", jvmArgsAppend)
        }
        if (profiler != null) {
            args += listOf("-prof", profiler)
        }
        if (include != null) {
            args += include
        }
        return args
    }

    companion object {
        fun resolve(root: Project): JmhRunSettings {
            val presetName = root.findProperty("preset")?.toString() ?: JmhPreset.SMOKE.presetName
            val preset = try {
                JmhPreset.named(presetName)
            } catch (unknown: IllegalArgumentException) {
                throw GradleException(unknown.message!!)
            }
            val include = root.findProperty("include")?.toString()?.takeIf { it.isNotBlank() }
            if (include != null) {
                try {
                    Pattern.compile(include)
                } catch (invalid: PatternSyntaxException) {
                    throw GradleException("invalid -Pinclude regex '$include': ${invalid.description}")
                }
            }
            val jfr = when (val value = root.findProperty("jfr")?.toString()) {
                null, "false" -> false
                "true" -> true
                else -> throw GradleException("-Pjfr must be true or false, got '$value'")
            }
            val params = root.findProperty("params")?.toString()
                ?.split(';')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: emptyList()
            for (param in params) {
                if (!Regex("[A-Za-z][A-Za-z0-9_]*=[^=]+").matches(param)) {
                    throw GradleException("-Pparams entries must look like name=a,b; got '$param'")
                }
            }
            val jvmArgsAppend = root.findProperty("jvmArgsAppend")?.toString()?.takeIf { it.isNotBlank() }
            val profiler = root.findProperty("prof")?.toString()?.takeIf { it.isNotBlank() }
            val settings = JmhRunSettings(root, preset, include, jfr, params, jvmArgsAppend, profiler)
            if (jfr) {
                if (!settings.jfrSettings.isFile) {
                    throw GradleException("missing JFR settings file ${settings.jfrSettings}")
                }
                if (settings.jfrSettings.absolutePath.any { it.isWhitespace() }) {
                    throw GradleException("the JFR settings path must not contain whitespace: ${settings.jfrSettings}")
                }
            }
            return settings
        }
    }
}

/** Serializes benchmark JVMs (one usage slot) and records which modules ran. */
abstract class JmhRunService : BuildService<BuildServiceParameters.None> {
    val ran: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    companion object {
        const val NAME = "ladybug4jJmhRuns"

        fun service(project: Project): Provider<JmhRunService> =
            project.gradle.sharedServices.registerIfAbsent(NAME, JmhRunService::class) {
                maxParallelUsages.set(1)
            }

        fun ran(project: Project): Set<String> = service(project).get().ran.toSet()
    }
}

/** Reads benchmark names from a JMH `META-INF/BenchmarkList` without JMH on the build classpath. */
object BenchmarkList {
    /**
     * The `<class>.<method>` names, as JMH matches includes against them. Each line starts with
     * `JMH`, followed by length-prefixed strings `S <length> <text>`: the user class, the
     * generated class, and the method.
     */
    fun names(file: File): List<String> =
        file.readLines().filter { it.startsWith("JMH ") }.map { line ->
            var position = 4
            val fields = ArrayList<String>(3)
            repeat(3) {
                require(line.startsWith("S ", position)) { "unexpected BenchmarkList line in $file: $line" }
                val lengthEnd = line.indexOf(' ', position + 2)
                val length = line.substring(position + 2, lengthEnd).toInt()
                fields += line.substring(lengthEnd + 1, lengthEnd + 1 + length)
                position = lengthEnd + 1 + length + 1
            }
            fields[0] + "." + fields[2]
        }.distinct()
}
