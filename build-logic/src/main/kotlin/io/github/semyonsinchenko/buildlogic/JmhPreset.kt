package io.github.semyonsinchenko.buildlogic

import groovy.json.JsonSlurper
import java.time.Duration

/**
 * The fixed JMH presets. The values come from the committed harness configuration
 * `benchmark/harness/harness-config.json` (keys `jmh.<preset>.*`), which the build-logic build
 * copies onto the plugin classpath, rather than from properties, so a preset name means the same
 * options in every run record. `smoke` is the local and agent scope; `full` is maintainer-run;
 * `grid` (change 124.10, design D6) sweeps large parameter grids on a session instance with two
 * forks and short iterations.
 */
enum class JmhPreset {
    SMOKE,
    FULL,
    GRID;

    val presetName: String = name.lowercase()

    val forks: Int get() = HarnessConfig.integer("jmh.$presetName.forks")
    val warmupIterations: Int get() = HarnessConfig.integer("jmh.$presetName.warmupIterations")
    val warmupTime: String get() = HarnessConfig.string("jmh.$presetName.warmupTime")
    val measurementIterations: Int get() = HarnessConfig.integer("jmh.$presetName.measurementIterations")
    val measurementTime: String get() = HarnessConfig.string("jmh.$presetName.measurementTime")
    val timeout: Duration get() = Duration.ofMinutes(HarnessConfig.integer("jmh.$presetName.timeoutMinutes").toLong())

    /** The JMH options every module run of this preset passes, before its result file and include. */
    fun options(): List<String> = listOf(
        "-f", forks.toString(),
        "-wi", warmupIterations.toString(),
        "-w", warmupTime,
        "-i", measurementIterations.toString(),
        "-r", measurementTime,
        "-prof", "gc",
        "-foe", "true",
        "-rf", "json",
    )

    companion object {
        /** The preset named [name]; fails naming the allowed presets otherwise. */
        fun named(name: String): JmhPreset =
            entries.firstOrNull { it.presetName == name }
                ?: throw IllegalArgumentException(
                    "unknown JMH preset '$name'; allowed presets: " +
                        entries.joinToString(", ") { it.presetName },
                )
    }
}

/** The harness configuration copied onto the plugin classpath; a missing or mistyped key fails naming it. */
internal object HarnessConfig {
    const val RESOURCE = "io/github/semyonsinchenko/buildlogic/harness-config.json"

    val values: Map<String, Any?> by lazy {
        val stream = HarnessConfig::class.java.classLoader.getResourceAsStream(RESOURCE)
            ?: throw IllegalStateException("the harness configuration $RESOURCE is missing from build-logic")
        @Suppress("UNCHECKED_CAST")
        stream.use { JsonSlurper().parse(it) as Map<String, Any?> }
    }

    fun integer(key: String): Int = when (val value = values[key]) {
        is Int -> value
        else -> throw IllegalStateException("the harness configuration has no integer under $key, found $value")
    }

    fun string(key: String): String = when (val value = values[key]) {
        is String -> value
        else -> throw IllegalStateException("the harness configuration has no string under $key, found $value")
    }
}
