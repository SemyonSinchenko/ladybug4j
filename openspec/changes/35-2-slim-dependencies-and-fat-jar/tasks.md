# Tasks

## 1. Remove the dependency leaks

- [x] 1.1 Record the current `:main:runtimeClasspath` closure with jar sizes (`timeout 300s ./gradlew :main:dependencies --configuration runtimeClasspath --no-daemon` plus the resolved file sizes) in `measurements/size.md` as the "before" listing; verify the file lists all 21 external modules and the total.
- [x] 1.2 Detach the `antlr` configuration from `api` in `parser/build.gradle.kts` with a comment naming the leak (design D1); verify `:parser:dependencies --configuration runtimeClasspath` shows `antlr4-runtime` and none of `antlr4`, `ST4`, `antlr-runtime`, `icu4j`, `treelayout`, and that `:parser:checkParserGeneration` and `:parser:test` pass unchanged.
- [x] 1.3 Add the `jackson-datatype-jsr310` and `commons-codec` exclusions to `LadybugJvmPlugin`, each with its one-line reason (design D2); verify neither appears in any JVM subproject's resolved `runtimeClasspath` or `testRuntimeClasspath`.
- [x] 1.4 Regenerate every affected lockfile with `--write-locks` and prune `gradle/verification-metadata.xml` to referenced artifacts; verify `git diff` of the lockfiles shows only the removed modules and `checkNoDynamicVersions` passes.
- [x] 1.5 Run the affected suites without the removed artifacts: `:parser:test`, `:common:test`, `:processor:test`, `:main:test` (bounded with `timeout`); verify all pass.

## 2. Runtime dependency allowlist

- [x] 2.1 Check the jars of `janino` and `commons-compiler` (and every other kept artifact) for bundled license files; vendor the missing texts (`antlr4-runtime` BSD-3-Clause, `flatbuffers-java` Apache-2.0, plus any found missing) under `licenses/` from the pinned upstream release, add `THIRD_PARTY_NOTICES.md` rows with source URLs, add a bundled-artifacts table mapping every allowlisted artifact to its license file (design D4), and extend `checkAttributionFiles`; verify `timeout 120s ./gradlew checkAttributionFiles --no-daemon` passes.
- [x] 2.2 Write `runtime-dependencies.json` (design D3) with every remaining external runtime artifact, its version, license, license source, `license-texts` map where the jar ships several licenses (design D3), and reason, and a placeholder budget; verify it is sorted by module and every reason and license source is non-empty.
- [x] 2.3 Add the root `checkRuntimeDependencies` task comparing the resolved `:main:runtimeClasspath` external components with the file both ways (added, missing, version drift, empty reason, missing license source) and wire it into `check`; verify it passes on the tree, and fails naming the artifact when an entry is temporarily removed, when an entry's version is temporarily changed, and when a reason is blanked (each probe reverted).
- [x] 2.4 Extend `tools/generate-build-manifest.py` with the `runtime-dependencies` section (artifacts and budget) and regenerate `build-manifest.json`; verify `checkBuildManifest` passes and fails after a temporary edit of `runtime-dependencies.json` (reverted).

## 3. Required JVM options at startup

- [x] 3.1 Add the ordered required-option list in `main` and extend `StartupValidator.validate()` to probe the vector module, native access and the `java.nio` opening, reporting every missing option in list order in one `StartupFailure` (design D5); verify `StartupValidatorTest` covers all eight present/missing combinations through the pure decision method, and the existing vector-module and platform tests still pass.
- [x] 3.2 Verify `timeout 600s ./gradlew :main:test --no-daemon` passes, proving every test and launcher JVM already passes all three options, and that `installDist`'s start script still launches `--support-matrix` successfully.

## 4. Fat jar

- [x] 4.1 Confirm that the pinned Gradle's `JavaExecSpec` launches a single-jar classpath without a main class as `java -jar` (a throwaway `providers.javaexec` probe on the plain `:main` jar); if it does not, stop and escalate per design D6 before continuing.
- [x] 4.2 Add the `mergeJarMetadata` task and the `fatJar` task in `main/build.gradle.kts` (design D4): fixed input order; exclusions for module descriptors, signatures and manifests; merged services; license texts deduplicated by hash into `META-INF/licenses/<SPDX-id>.txt`; one combined `META-INF/NOTICE`; the repository license files; `DuplicatesStrategy.FAIL`; reproducible order and timestamps; and the manifest attributes. Wire root `assemble` to it. Verify the jar contains `Main-Class`, `Multi-Release: true`, `Add-Opens` and `Enable-Native-Access`; no `module-info.class` and no signature files; exactly one Apache-2.0 text, one MIT text and one `LicenseRef-FastDoubleParser-thirdparty` text; one `META-INF/NOTICE` with each of the eight distinct notice texts once; and the Arrow C Data JNI resource at its original path.
- [x] 4.3 Probe the merge rules with throwaway inputs: two inputs registering the same service interface yield both providers once, in first-seen order; two identical license texts are stored once; two different notices both appear in the combined `NOTICE`; two different texts mapped to one SPDX id fail the build, naming both artifacts; and a license file with no `license-texts` entry under a compound `license` fails naming the path. Also verify that the real merged `com.fasterxml.jackson.core.JsonFactory` and `ObjectCodec` service files equal their source lines.
- [x] 4.4 Verify reproducibility: build `fatJar` twice from a clean `build/` and compare SHA-256; record the hash and both builds' identity in `measurements/size.md`.
- [x] 4.5 Measure the jar, set `fat-jar-budget-bytes` (measured + 5 %, rounded up to 64 KiB), add `checkFatJarSize` to `check` reporting size, budget and the five largest bundled artifacts, regenerate `build-manifest.json`, and add the "after" listing to `measurements/size.md`; verify the check passes and fails with a temporarily lowered budget (reverted).
- [x] 4.6 Add `./gradlew :main:fatJar` to the standard-commands table in `README.md`; verify the documented command builds `main/build/libs/ladybug4j-<version>-all.jar`.

## 5. Fat-jar smoke run

- [x] 5.1 Add the `smoke` source set to `:main` compiled against the fat jar only, add it to the `NativeProcessGateTest` scanned source sets, and write `FatJarSmoke` (design D6): open the committed benchmark-small fixture through `ClientSession`, run the filter query under eager codegen, import through `Data.importArrayStream`, compare rows with hand-checked values, assert the profile reports a compiled stage, release everything, and enforce a wall-clock watchdog; verify the source set compiles with no other classpath entry and the gate test reports the added classes.
- [x] 5.2 Add the `fatJarSmoke` task running the four steps of design D6 with `providers.javaexec` on the JDK 25 toolchain launcher, bounded by a task timeout, and wire it into `check`; verify it passes, and that `checkOfflineVerifiers` still passes with the task in the graph.
- [x] 5.3 Probe the failure paths: temporarily exclude `jackson-databind` from the jar (smoke step 4 fails with a class-loading error), and temporarily drop `Add-Opens` from the manifest (step 1 fails naming `--add-opens=java.base/java.nio=ALL-UNNAMED`); revert both and record the observed diagnostics in `measurements/size.md`.

## 6. Integration gates

- [x] 6.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`; verify all pass (rerun known flaky tests alone before attributing a failure to this change).
- [x] 6.2 Run `openspec validate 35-2-slim-dependencies-and-fat-jar --strict`; verify the support-matrix delta is empty (`:main:writeSupportMatrix` leaves `support-matrix.json` unchanged) and `git status --porcelain` lists every new file of the change (allowlist, vendored licenses, smoke sources, measurements) for the maintainer's commit.

## Workflow follow-up

- The maintainer commits from the host; verify the committed tree alone builds and passes `check`.
- Archive the change and sync the `project/baseline` delta into the main spec.
