## 1. Root build skeleton

- [x] 1.1 Check in the Gradle 9.8.1 wrapper and a minimal root `build.gradle.kts`/`settings.gradle.kts` with group `io.github.semyonsinchenko` and root artifact `ladybug4j`; verify `./gradlew tasks` runs on a JDK 25 toolchain
- [x] 1.2 Add `gradle/libs.versions.toml` with the pinned catalog (Arrow 19.0.0, Janino 3.1.12, ANTLR 4.13.2, JUnit, formatter) and a `build-logic` convention plugin set applying the JDK 25 toolchain; verify a scratch subproject compiles with JDK 25 bytecode
- [x] 1.3 Create the stage-01 subprojects from design D1 (feasibility-spike module, parser-sources home for copied grammar, benchmark harness packaging) and record the build-only exception (subprojects join in their roadmap stage) in `openspec/README.md` or the change notes; verify `./gradlew projects` lists exactly the intended set
- [x] 1.4 Configure the root distribution so the assembled artifact is `ladybug4j-<version>.zip`; verify `./gradlew assemble` produces it

## 2. Dependency locking and offline builds

- [x] 2.1 Enable Gradle dependency locking for all configurations and commit generated lockfiles; verify `./gradlew dependencies` reports locked versions
- [x] 2.2 Generate `gradle/verification-metadata.xml` with checksums for all resolved artifacts and wire it into the build; verify a tampered checksum fails the build
- [x] 2.3 Add a build check that fails on dynamic versions (`+`, `latest`, ranges) with a diagnostic naming the declaration; verify with a deliberate violation
- [x] 2.4 Run one online `./gradlew --write-locks` bootstrap, then verify `./gradlew build --offline` succeeds from cache
- [x] 2.5 Add the pinned, hashed Python requirements file for the harness and a documented install command; verify a fresh virtualenv installs from it and the checksums pass

## 3. Vector API configuration and launch diagnostics

- [x] 3.1 Extend the convention plugin to apply `--add-modules jdk.incubator.vector` to compileJava, compileTestJava, test, integrationTest, and JavaExec/application JVMs; verify a Vector API compile+run works from a test JVM
- [x] 3.2 Implement the startup validator that checks the boot layer for `jdk.incubator.vector` and required platform properties, failing with a named-requirement message before any query processing; verify non-zero exit and message on a JVM launched without the flag
- [x] 3.3 Embed the incubator flag in the distribution start scripts; verify the installed distribution launches on a supported JVM and fails clearly without it

## 4. Platform gate

- [x] 4.1 Implement the single platform-validation step (x86-64, little-endian, Linux/POSIX) in the native-open path raising the stable unsupported-platform error before any file access; verify unit tests cover each rejection with no file opened (temporary files prove absence of access)

## 5. Licensing and attribution

- [x] 5.1 Add root `LICENSE` (WTFPL 2 text), `THIRD_PARTY_NOTICES.md` covering Ladybug MIT, openCypher Apache-2.0, the MIT benchmark workload, and LDBC/GDC CC BY 4.0, plus vendored full texts under `licenses/`; verify all four sources are represented
- [x] 5.2 Add provenance headers to copied files and a Gradle check task validating attribution-file presence; verify the task fails when a file is removed and passes on the tree

## 6. Grammar and workload provenance

- [x] 6.1 Copy the ANTLR grammar inputs from Ladybug tag `v0.21.1` into the parser-sources subproject and write the grammar provenance manifest (upstream URL, tag, source paths, SHA-256 checksums, generated/source status, every Java-target modification); verify committed checksums recompute
- [x] 6.2 Add the check task recomputing grammar checksums and verifying the manifest lists every copied file; verify it fails on an unlisted or modified copy
- [x] 6.3 Vendor the canonical 30-query workload from one pinned `prrao87/graph-benchmark-ldbc` revision with schema-generation inputs, expected ordering, and required syntax/operators/types recorded; verify all 30 queries match their recorded SHA-256 checksums
- [x] 6.4 Write the workload provenance manifest recording the upstream revision, every local change, and the ordering; verify a reviewer can diff vendored text against upstream using only the manifest

## 7. Native fixture tooling

- [x] 7.1 Implement the harness script that clones Ladybug at tag `v0.21.1`, verifies the tag and the built binary's reported version, and fails otherwise; verify failure on a wrong tag in a scratch clone
- [x] 7.2 Implement deterministic-schema small checkpointed database and WAL fixture generation through the native shell, plus the metadata manifest (compiler, ABI, page size, vector capacity, storage version, checksums); verify two runs have identical oracle-visible content and record the pinned source's UUID-derived raw-byte nondeterminism
- [x] 7.3 Commit the small fixtures under the size threshold with a size-guard check and documented regeneration commands for larger ones; verify the guard fails an oversized blob
- [x] 7.4 Ensure native binaries stay in a build cache outside version control and out of the Java distribution; verify the distribution zip contains none

## 8. Native-oracle runner

- [x] 8.1 Define the recorded query-script format (fixture reference, query, parameters) and implement the runner executing it through the native shell; verify one recorded query round-trips against a committed fixture
- [x] 8.2 Emit machine-readable JSON with the query, raw captured output, result schema, values with null markers, errors, and ordering metadata; verify a known query produces the documented shape and that a parse failure propagates as an error rather than being skipped

## 9. Feasibility spike (sanctioned buffer adapter)

- [x] 9.1 Add the spike module with the adapter class that extracts an Arrow buffer's base address once and hands out bounded `MemorySegment` views; kernels/tests use only segment/vector types
- [x] 9.2 Write the spike test proving identical base address and byte visibility across Vector API load/store through the view, access rejection after owner close, and Arrow allocator release only after the final lease closes; verify the test passes under production flags
- [x] 9.3 Write the spike test compiling a Janino class (in-test, production flag set) that reads and writes the segment; verify it passes and record the accepted adapter mechanism and flag set for stage 05
- [x] 9.4 Verify the forbidden-API rule holds: no `MemorySegment.ofAddress` in kernels, no `ArrowBuf.memoryAddress()` or internal Netty APIs outside the adapter; document the adapter as the sanctioned boundary and add an architecture test or check enforcing the boundary

## 10. Build manifest

- [x] 10.1 Implement the Gradle task generating the JSON build manifest (all pinned versions, platform assumptions, compatibility levels F0/W0/F1/I0/F2-HASH/F2-ART/Q1, Ladybug tag, grammar checksums, workload and per-query checksums, schema revision, benchmark revision, spike outcome) and commit the generated file; verify `./gradlew generateBuildManifest` is idempotent
- [x] 10.2 Wire CI-local verification: regenerate and diff the manifest, and re-run grammar/workload checksum checks; verify hand-editing the manifest fails the check

## 11. Standard commands and documentation

- [x] 11.1 Wire the standard Gradle tasks: `build`, `test`, `integrationTest`, `format`, `compatibilityFixtures`, `differentialTest`, `installShellDist`, and a guarded `benchmark` that refuses local full runs by default and documents the AWS procedure; verify each task exists and its small-scope run succeeds
- [x] 11.2 Document the commands, the one-time online bootstrap, platform requirements, and fixture regeneration in the README; verify a fresh-clone reader can follow it without asking

## 12. CI smoke workflow

- [x] 12.1 Add the GitHub Actions workflow on a pinned x86-64 Linux runner image executing build and the six smoke checks (build, spike, Vector API launch, ANTLR generation, Janino helper access, attribution presence); verify the workflow passes on a push and no benchmark or native build runs in it

## 13. Acceptance verification

- [x] 13.1 In a scratch clone without the `ladybug/` submodule, run the documented bootstrap and full smoke set offline; verify clean-checkout acceptance from the spec
- [x] 13.2 Run `git diff --check` and the strict OpenSpec validation for this change; verify no whitespace errors and the change validates
