package io.github.semyonsinchenko.buildlogic

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.gradle.api.GradleException

/**
 * Merges the shared `META-INF` metadata of the fat jar's inputs, which the jar task itself excludes
 * from every input:
 * - service files keep provider lines in first-seen input order, without duplicates or comments;
 * - license texts are stored once per distinct text as `META-INF/licenses/<id>.txt`, where the id
 *   comes from the input's allowlist entry; two different texts under one id fail the merge;
 * - notices are combined into one `META-INF/NOTICE`, each distinct text once, under a heading
 *   naming every artifact and path that ships it.
 *
 * Inputs are read in the given order, so the output depends only on that order and the bytes.
 */
class JarMetadataMerger {

    /**
     * One jar or directory on the fat jar's classpath. [license] is the allowlist SPDX expression,
     * null for project outputs; [licenseTexts] maps license file paths to ids; [licenseFromJar] is
     * true when the allowlist says the texts come from the jar itself.
     */
    data class Input(
        val label: String,
        val file: File,
        val license: String?,
        val licenseTexts: Map<String, String>,
        val licenseFromJar: Boolean,
    )

    private class StoredText(val bytes: ByteArray, val hash: String, val firstOwner: String)

    fun merge(inputs: List<Input>, outputDir: File) {
        val services = linkedMapOf<String, LinkedHashSet<String>>()
        val licenses = linkedMapOf<String, StoredText>()
        val notices = linkedMapOf<String, Pair<ByteArray, MutableList<String>>>()
        for (input in inputs) {
            var licenseFiles = 0
            forEachEntry(input.file) { path, bytes ->
                when {
                    path.startsWith(SERVICES) && path.length > SERVICES.length -> {
                        val providers = services.getOrPut(path) { LinkedHashSet() }
                        for (line in String(bytes, Charsets.UTF_8).lines()) {
                            val provider = line.substringBefore('#').trim()
                            if (provider.isNotEmpty()) {
                                providers += provider
                            }
                        }
                    }
                    isLicense(path) -> {
                        licenseFiles++
                        storeLicense(input, path, bytes, licenses)
                    }
                    isNotice(path) -> {
                        val owner = "${input.label} ($path)"
                        notices.getOrPut(sha256(bytes)) { bytes to mutableListOf() }.second += owner
                    }
                }
            }
            if (input.licenseFromJar && licenseFiles == 0) {
                throw GradleException(
                    "${input.label}: allowlist license source is `jar` but ${input.file.name} ships no license file; " +
                        "vendor its text under licenses/ and name it in runtime-dependencies.json"
                )
            }
        }
        outputDir.deleteRecursively()
        for ((path, providers) in services) {
            write(outputDir, path, providers.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        }
        for ((id, text) in licenses) {
            write(outputDir, "META-INF/licenses/$id.txt", text.bytes)
        }
        if (notices.isNotEmpty()) {
            write(outputDir, "META-INF/NOTICE", combinedNotice(notices.values).toByteArray(Charsets.UTF_8))
        }
    }

    private fun storeLicense(input: Input, path: String, bytes: ByteArray, licenses: MutableMap<String, StoredText>) {
        val owner = "${input.label} ($path)"
        val id = input.licenseTexts[path]
            ?: input.license?.takeUnless { isCompound(it) }
            ?: throw GradleException(
                "$owner: no license id for this file; add it to the artifact's license-texts in runtime-dependencies.json"
            )
        val hash = sha256(bytes)
        val stored = licenses[id]
        if (stored == null) {
            licenses[id] = StoredText(bytes, hash, owner)
        } else if (stored.hash != hash) {
            throw GradleException(
                "two different license texts map to $id: ${stored.firstOwner} and $owner; " +
                    "give one of them its own id in runtime-dependencies.json"
            )
        }
    }

    private fun combinedNotice(notices: Collection<Pair<ByteArray, List<String>>>): String {
        val sections = notices.map { (bytes, owners) -> owners.sorted() to String(bytes, Charsets.UTF_8) }
            .sortedBy { it.first.first() }
        val out = StringBuilder()
        out.append("Combined NOTICE files of the third-party artifacts bundled in this jar.\n")
        out.append("Each distinct notice appears once, under every artifact that ships it.\n")
        for ((owners, text) in sections) {
            out.append("\n==== ").append(owners.joinToString(", ")).append("\n\n")
            out.append(text)
            if (!text.endsWith("\n")) {
                out.append('\n')
            }
        }
        return out.toString()
    }

    private fun forEachEntry(input: File, action: (String, ByteArray) -> Unit) {
        if (input.isDirectory) {
            input.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(input).invariantSeparatorsPath to it }
                .filter { it.first.startsWith("META-INF/") }
                .sortedBy { it.first }
                .forEach { (path, file) -> action(path, file.readBytes()) }
        } else if (input.isFile) {
            ZipFile(input).use { zip ->
                for (entry in zip.entries().toList().sortedBy { it.name }) {
                    if (!entry.isDirectory && entry.name.startsWith("META-INF/")) {
                        action(entry.name, zip.getInputStream(entry).use { it.readBytes() })
                    }
                }
            }
        }
    }

    private fun write(outputDir: File, path: String, bytes: ByteArray) {
        val target = outputDir.resolve(path)
        target.parentFile.mkdirs()
        target.writeBytes(bytes)
    }

    companion object {
        private const val SERVICES = "META-INF/services/"

        /** Jar-task exclusion patterns for the files this merger owns, in Ant syntax. */
        val MERGED_PATTERNS = listOf(
            "META-INF/services/**",
            "META-INF/LICENSE*",
            "META-INF/*-LICENSE",
            "META-INF/NOTICE*",
            "META-INF/*-NOTICE",
        )

        private val LICENSE = Regex("META-INF/(LICENSE[^/]*|[^/]+-LICENSE)")
        private val NOTICE = Regex("META-INF/(NOTICE[^/]*|[^/]+-NOTICE)")
        private val COMPOUND = Regex("""\s(AND|OR|WITH)\s|[()]""")

        fun isLicense(path: String): Boolean = LICENSE.matches(path)

        fun isNotice(path: String): Boolean = NOTICE.matches(path)

        private fun isCompound(license: String): Boolean = COMPOUND.containsMatchIn(license)

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
