package io.github.semyonsinchenko.buildlogic

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.gradle.api.GradleException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

/** The fat jar's metadata merge rules over hand-built input jars. */
class JarMetadataMergerTest {

    @TempDir
    lateinit var dir: File

    private val apache = "Apache License text\n"

    private fun jar(name: String, vararg entries: Pair<String, String>): File {
        val file = dir.resolve("$name.jar")
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, text) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    private fun input(label: String, file: File, license: String = "Apache-2.0", texts: Map<String, String> = emptyMap()) =
        JarMetadataMerger.Input(label, file, license, texts, true)

    private fun merge(vararg inputs: JarMetadataMerger.Input): File {
        val out = dir.resolve("out")
        JarMetadataMerger().merge(inputs.toList(), out)
        return out
    }

    @Test
    fun servicesKeepEveryProviderOnceInFirstSeenOrder() {
        val first = jar(
            "a",
            "META-INF/LICENSE" to apache,
            "META-INF/services/x.Api" to "# comment\nz.First\ny.Second\n",
        )
        val second = jar(
            "b",
            "META-INF/LICENSE" to apache,
            "META-INF/services/x.Api" to "y.Second\n\na.Third # trailing\n",
        )
        val out = merge(input("g:a", first), input("g:b", second))
        assertEquals("z.First\ny.Second\na.Third\n", out.resolve("META-INF/services/x.Api").readText())
    }

    @Test
    fun identicalLicenseTextsAreStoredOnce() {
        val out = merge(
            input("g:a", jar("a", "META-INF/LICENSE" to apache)),
            input("g:b", jar("b", "META-INF/LICENSE.txt" to apache)),
        )
        assertEquals(listOf("Apache-2.0.txt"), out.resolve("META-INF/licenses").list()!!.sorted())
        assertEquals(apache, out.resolve("META-INF/licenses/Apache-2.0.txt").readText())
    }

    @Test
    fun differentNoticesAreCombinedUnderTheirArtifacts() {
        val out = merge(
            input("g:b", jar("b", "META-INF/LICENSE" to apache, "META-INF/NOTICE" to "Notice B\n")),
            input("g:a", jar("a", "META-INF/LICENSE" to apache, "META-INF/NOTICE" to "Notice A")),
            input("g:c", jar("c", "META-INF/LICENSE" to apache, "META-INF/NOTICE" to "Notice B\n")),
        )
        val notice = out.resolve("META-INF/NOTICE").readText()
        assertTrue(notice.contains("\n==== g:a (META-INF/NOTICE)\n\nNotice A\n"), notice)
        assertTrue(notice.contains("\n==== g:b (META-INF/NOTICE), g:c (META-INF/NOTICE)\n\nNotice B\n"), notice)
        assertTrue(notice.indexOf("==== g:a") < notice.indexOf("==== g:b"), notice)
        assertEquals(1, Regex("Notice B").findAll(notice).count())
    }

    @Test
    fun differentTextsUnderOneIdFailNamingBothArtifacts() {
        val failure = assertThrows<GradleException> {
            merge(
                input("g:a", jar("a", "META-INF/LICENSE" to apache)),
                input("g:b", jar("b", "META-INF/LICENSE" to "Another text\n")),
            )
        }
        assertTrue(failure.message!!.contains("g:a (META-INF/LICENSE)"), failure.message)
        assertTrue(failure.message!!.contains("g:b (META-INF/LICENSE)"), failure.message)
    }

    @Test
    fun licenseFileWithoutIdUnderCompoundLicenseFailsNamingThePath() {
        val file = jar("a", "META-INF/LICENSE" to apache, "META-INF/thirdparty-LICENSE" to "MIT text\n")
        val failure = assertThrows<GradleException> {
            merge(input("g:a", file, "Apache-2.0 AND MIT", mapOf("META-INF/LICENSE" to "Apache-2.0")))
        }
        assertTrue(failure.message!!.contains("g:a (META-INF/thirdparty-LICENSE)"), failure.message)
    }

    @Test
    fun licenseTextsMapNamesEachTextOfAMultiLicenseJar() {
        val file = jar("a", "META-INF/LICENSE" to apache, "META-INF/thirdparty-LICENSE" to "MIT text\n")
        val out = merge(
            input(
                "g:a",
                file,
                "Apache-2.0 AND MIT",
                mapOf("META-INF/LICENSE" to "Apache-2.0", "META-INF/thirdparty-LICENSE" to "MIT"),
            )
        )
        assertEquals(listOf("Apache-2.0.txt", "MIT.txt"), out.resolve("META-INF/licenses").list()!!.sorted())
    }

    @Test
    fun jarLicenseSourceWithoutLicenseFileFails() {
        val failure = assertThrows<GradleException> { merge(input("g:a", jar("a", "a/A.class" to "x"))) }
        assertTrue(failure.message!!.contains("g:a"), failure.message)
    }

    @Test
    fun vendoredLicenseSourceNeedsNoJarText() {
        val out = merge(JarMetadataMerger.Input("g:a", jar("a", "a/A.class" to "x"), "MIT", emptyMap(), false))
        assertFalse(out.resolve("META-INF/licenses").exists())
    }
}
