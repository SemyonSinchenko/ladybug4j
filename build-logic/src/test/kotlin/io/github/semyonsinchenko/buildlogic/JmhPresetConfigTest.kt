package io.github.semyonsinchenko.buildlogic

import groovy.json.JsonSlurper
import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The JMH presets read the committed harness configuration: the plugin classpath copy is the
 * committed file, every `jmh.<preset>.*` key exists with its type, and JmhPreset.kt hard-codes no
 * preset size.
 */
class JmhPresetConfigTest {

    private val committed = File("../benchmark/harness/harness-config.json")

    @Test
    fun theClasspathCopyIsTheCommittedFile() {
        assertEquals(JsonSlurper().parse(committed), HarnessConfig.values)
    }

    @Test
    fun everyPresetKeyHasItsType() {
        for (preset in JmhPreset.entries) {
            val prefix = "jmh.${preset.presetName}."
            for (key in listOf("forks", "warmupIterations", "measurementIterations", "timeoutMinutes")) {
                assertTrue(HarnessConfig.values[prefix + key] is Int, prefix + key)
            }
            for (key in listOf("warmupTime", "measurementTime")) {
                assertTrue(HarnessConfig.values[prefix + key] is String, prefix + key)
            }
            assertTrue(preset.timeout.toMinutes() > 0, "${preset.presetName} needs a finite timeout")
        }
        val presetsInFile = HarnessConfig.values.keys.filter { it.startsWith("jmh.") }
            .map { it.split('.')[1] }.toSet()
        assertEquals(JmhPreset.entries.map { it.presetName }.toSet(), presetsInFile)
    }

    @Test
    fun theSmokeOptionsComeFromTheFile() {
        val values = HarnessConfig.values
        assertEquals(
            listOf(
                "-f", values["jmh.smoke.forks"].toString(),
                "-wi", values["jmh.smoke.warmupIterations"].toString(),
                "-w", values["jmh.smoke.warmupTime"].toString(),
                "-i", values["jmh.smoke.measurementIterations"].toString(),
                "-r", values["jmh.smoke.measurementTime"].toString(),
                "-prof", "gc", "-foe", "true", "-rf", "json",
            ),
            JmhPreset.SMOKE.options(),
        )
    }

    @Test
    fun thePresetSourceHardCodesNoSize() {
        val source = File("src/main/kotlin/io/github/semyonsinchenko/buildlogic/JmhPreset.kt").readText()
        assertTrue(!Regex("""(SMOKE|FULL|GRID)\(""").containsMatchIn(source), "a preset passes literal sizes")
        assertTrue(!Regex("""Duration\.of\w+\(\d""").containsMatchIn(source), "a preset hard-codes its timeout")
    }
}
