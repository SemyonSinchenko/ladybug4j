# Runtime closure and fat-jar size

Scope: `:main:runtimeClasspath` as resolved from the committed lockfiles on Gradle 9.8.1,
JDK 25 toolchain, inside the dev container. Sizes are the resolved jar file sizes in bytes
(`incoming.artifacts` of the configuration). Project subprojects are not listed.

## Before (tree at `1789c40`)

21 external module components; 20 jars. `com.fasterxml.jackson:jackson-bom:2.21.0` is a
platform component that contributes no jar.

| Module | Jar | Bytes |
| --- | --- | ---: |
| `com.fasterxml.jackson.core:jackson-annotations:2.21` | jackson-annotations-2.21.jar | 82104 |
| `com.fasterxml.jackson.core:jackson-core:2.21.0` | jackson-core-2.21.0.jar | 594496 |
| `com.fasterxml.jackson.core:jackson-databind:2.21.0` | jackson-databind-2.21.0.jar | 1701513 |
| `com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.0` | jackson-datatype-jsr310-2.21.0.jar | 136581 |
| `com.fasterxml.jackson:jackson-bom:2.21.0` | (platform, no jar) | 0 |
| `com.google.flatbuffers:flatbuffers-java:25.2.10` | flatbuffers-java-25.2.10.jar | 110881 |
| `com.ibm.icu:icu4j:72.1` | icu4j-72.1.jar | 14386028 |
| `commons-codec:commons-codec:1.21.0` | commons-codec-1.21.0.jar | 402494 |
| `org.abego.treelayout:org.abego.treelayout.core:1.0.3` | org.abego.treelayout.core-1.0.3.jar | 26773 |
| `org.antlr:ST4:4.3.4` | ST4-4.3.4.jar | 251081 |
| `org.antlr:antlr-runtime:3.5.3` | antlr-runtime-3.5.3.jar | 173220 |
| `org.antlr:antlr4-runtime:4.13.2` | antlr4-runtime-4.13.2.jar | 326307 |
| `org.antlr:antlr4:4.13.2` | antlr4-4.13.2.jar | 1350599 |
| `org.apache.arrow:arrow-c-data:19.0.0` | arrow-c-data-19.0.0.jar | 126886 |
| `org.apache.arrow:arrow-format:19.0.0` | arrow-format-19.0.0.jar | 121518 |
| `org.apache.arrow:arrow-memory-core:19.0.0` | arrow-memory-core-19.0.0.jar | 118167 |
| `org.apache.arrow:arrow-memory-unsafe:19.0.0` | arrow-memory-unsafe-19.0.0.jar | 10256 |
| `org.apache.arrow:arrow-vector:19.0.0` | arrow-vector-19.0.0.jar | 1594858 |
| `org.codehaus.janino:commons-compiler:3.1.12` | commons-compiler-3.1.12.jar | 171943 |
| `org.codehaus.janino:janino:3.1.12` | janino-3.1.12.jar | 956369 |
| `org.slf4j:slf4j-api:2.0.17` | slf4j-api-2.0.17.jar | 69908 |
| **Total** | 20 jars | **22711982** |

## After (this change)

14 external module components; 13 jars (`jackson-bom` again contributes none). Removed:
`antlr4`, `ST4`, `antlr-runtime`, `icu4j`, `treelayout` (ANTLR tool leak, design D1),
`jackson-datatype-jsr310` and `commons-codec` (design D2): 16726776 bytes of jars.

| Module | Jar | Bytes |
| --- | --- | ---: |
| `com.fasterxml.jackson.core:jackson-annotations:2.21` | jackson-annotations-2.21.jar | 82104 |
| `com.fasterxml.jackson.core:jackson-core:2.21.0` | jackson-core-2.21.0.jar | 594496 |
| `com.fasterxml.jackson.core:jackson-databind:2.21.0` | jackson-databind-2.21.0.jar | 1701513 |
| `com.google.flatbuffers:flatbuffers-java:25.2.10` | flatbuffers-java-25.2.10.jar | 110881 |
| `org.antlr:antlr4-runtime:4.13.2` | antlr4-runtime-4.13.2.jar | 326307 |
| `org.apache.arrow:arrow-c-data:19.0.0` | arrow-c-data-19.0.0.jar | 126886 |
| `org.apache.arrow:arrow-format:19.0.0` | arrow-format-19.0.0.jar | 121518 |
| `org.apache.arrow:arrow-memory-core:19.0.0` | arrow-memory-core-19.0.0.jar | 118167 |
| `org.apache.arrow:arrow-memory-unsafe:19.0.0` | arrow-memory-unsafe-19.0.0.jar | 10256 |
| `org.apache.arrow:arrow-vector:19.0.0` | arrow-vector-19.0.0.jar | 1594858 |
| `org.codehaus.janino:commons-compiler:3.1.12` | commons-compiler-3.1.12.jar | 171943 |
| `org.codehaus.janino:janino:3.1.12` | janino-3.1.12.jar | 956369 |
| `org.slf4j:slf4j-api:2.0.17` | slf4j-api-2.0.17.jar | 69908 |
| **Total** | 13 jars | **5985206** |

## Fat jar

`ladybug4j-0.1.0-all.jar` (`./gradlew :main:fatJar`), Gradle 9.8.1, JDK 25 toolchain
(Temurin 25.0.4.1), x86-64 Linux dev container:

- Size: 8239288 bytes. It holds the 13 jars above (resolution order), the 14 project
  subproject outputs, and the merged metadata. `arrow-c-data`'s JNI libraries for every
  platform it ships are kept at their original paths.
- Budget (`fat-jar-budget-bytes` in `runtime-dependencies.json`): measured + 5 %, rounded up
  to the next 64 KiB: ⌈8239288 × 1.05 / 65536⌉ × 65536 = 8716288 bytes.
- License texts: `META-INF/licenses/Apache-2.0.txt` (one copy for nine jar files),
  `MIT.txt` (slf4j-api) and `LicenseRef-FastDoubleParser-thirdparty.txt` (jackson-core),
  beside the repository's vendored `licenses/` files. The Apache-2.0 bytes also appear in the
  vendored `openCypher-Apache-2.0.txt` and `flatbuffers-Apache-2.0.txt`, which keep their
  repository names so `THIRD_PARTY_NOTICES.md` paths resolve.
- `META-INF/NOTICE`: eight sections, one per distinct notice text of the nine notice files.

### Reproducibility

Two builds, each `./gradlew clean` then `./gradlew :main:fatJar --no-build-cache` from the
same working tree:

| Build | SHA-256 | Bytes |
| --- | --- | ---: |
| 1 | `4ded5af5a961abe1b2eccebd4b1af82a9bc560d825b0138c251a5a38a3abd73f` | 8239288 |
| 2 | `4ded5af5a961abe1b2eccebd4b1af82a9bc560d825b0138c251a5a38a3abd73f` | 8239288 |

## Smoke failure probes (task 5.3)

Each probe was a temporary edit of `main/build.gradle.kts`, reverted afterwards; the jar
rebuilt after the revert has the SHA-256 recorded above.

1. `com/fasterxml/jackson/databind/**` added to the fat-jar exclusions. Steps 1–3 pass (the
   launcher does not touch Jackson); step 4 fails:

   ```
   > fatJarSmoke step 4 (FatJarSmoke on the jar plus the smoke classes): the smoke driver failed (exit 1)
   FatJarSmoke: FAILED
   io.github.semyonsinchenko.ladybug4j.main.client.ClientException: java.lang.NoClassDefFoundError: com/fasterxml/jackson/databind/util/ByteBufferBackedInputStream (caused by java.lang.ClassNotFoundException: com.fasterxml.jackson.databind.util.ByteBufferBackedInputStream)
       at io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors.internal(ClientErrors.java:63)
       at io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors.map(ClientErrors.java:37)
       at io.github.semyonsinchenko.ladybug4j.main.client.ClientSession.profile(ClientSession.java:497)
   ```

   The first run of this probe passed because `fatJar` stayed up to date: Gradle does not
   fingerprint child-spec excludes over archive trees. The task now declares the exclusion
   list as an input property, and the probe was repeated with the result above.

2. `Add-Opens` removed from the manifest. Step 1 fails:

   ```
   > fatJarSmoke step 1 (-jar --version): expected exit 0 and first line `ladybug4j 0.1.0` (exit 1)
   ladybug4j: missing required JVM options: --add-opens=java.base/java.nio=ALL-UNNAMED; start the JVM with --add-opens=java.base/java.nio=ALL-UNNAMED
   ```

3. Watchdog: `FatJarSmoke <fixture> 0` run directly prints
   `FatJarSmoke: watchdog halted the JVM after 0 s` and exits 3.
