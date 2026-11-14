package io.github.semyonsinchenko.buildlogic

import java.time.Duration

/**
 * The fixed JMH presets. The values live here rather than in properties so a preset name means the
 * same options in every run record. `smoke` is the local and agent scope; `full` is maintainer-run;
 * `grid` (change 124.10, design D6) sweeps large parameter grids on a session instance with two
 * forks and short iterations.
 */
enum class JmhPreset(
    val forks: Int,
    val warmupIterations: Int,
    val warmupTime: String,
    val measurementIterations: Int,
    val measurementTime: String,
    val timeout: Duration,
) {
    SMOKE(1, 2, "1s", 3, "1s", Duration.ofMinutes(20)),
    FULL(3, 5, "2s", 10, "2s", Duration.ofHours(6)),
    GRID(2, 3, "1s", 5, "1s", Duration.ofHours(4));

    val presetName: String = name.lowercase()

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
