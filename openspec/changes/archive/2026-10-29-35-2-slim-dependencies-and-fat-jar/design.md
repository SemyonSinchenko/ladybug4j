# Design

## Context

See proposal.md for motivation. Facts that shape the approach:

- `:main`'s `runtimeClasspath` lockfile (`main/gradle.lockfile`) lists 21 external
  modules. Five of them (`antlr4`, `ST4`, `antlr-runtime`, `icu4j`, `treelayout`) arrive
  only because the Gradle `antlr` plugin makes `api` extend `antlr` in `:parser`. No
  hand-written source imports them; `parser/build.gradle.kts` already runs the tool
  through the `antlr` configuration for `checkParserGeneration`.
- `arrow-vector` pulls `jackson-datatype-jsr310` and `commons-codec`; no Ladybug4j
  source references either.
- Jar metadata of the remaining artifacts (inspected from the installed distribution):
  - `jackson-core`, `jackson-databind`, `slf4j-api` are `Multi-Release: true` and carry
    `META-INF/versions/9/module-info.class`; Arrow and `jackson-annotations` carry a root
    `module-info.class`.
  - `META-INF/services` files exist in `jackson-core` (`JsonFactory`), `jackson-databind`
    (`ObjectCodec`) and `janino` (`ICompilerFactory`); no two kept artifacts register the
    same interface today, but the merge rule must not depend on that.
  - `META-INF/LICENSE` and `META-INF/NOTICE` collide across Jackson and Arrow jars. The
    ten license files have three distinct texts: nine are the byte-identical Apache-2.0
    text (Arrow ×5, Jackson ×3, `FastDoubleParser-LICENSE`), 3.9 KB compressed each;
    `slf4j-api` has an MIT `META-INF/LICENSE.txt`; `jackson-core` also ships
    `META-INF/thirdparty-LICENSE`, a combined text for code FastDoubleParser derives from
    fast_double_parser (BSL-1.0), fast_float (MIT) and bigint (BSD-2-Clause). The nine
    `NOTICE` files (Arrow ×5, `jackson-core` `NOTICE` and `FastDoubleParser-NOTICE`,
    `jackson-databind`, `jackson-annotations`) have eight distinct contents, 0.1–2 KB each;
    only databind and annotations share one.
  - `flatbuffers-java`, `antlr4-runtime`, `janino` and `commons-compiler` ship no license
    file. `janino` and `commons-compiler` carry `META-INF/DUMMY.SF` and `DUMMY.DSA`
    signature files.
  - `arrow-c-data` carries its JNI library as a resource that Arrow extracts at runtime;
    that resource path must survive bundling unchanged.
- The application plugin already passes `--add-modules jdk.incubator.vector`,
  `--enable-native-access=ALL-UNNAMED` and `--add-opens=java.base/java.nio=ALL-UNNAMED`
  (`main/build.gradle.kts`). `StartupValidator` checks only the JDK version, the vector
  module and the platform.
- Main-spec constraints that bind the smoke test: no class compiled into a subproject's
  main or test output may start a process (`NativeProcessGateTest`), and every `Exec`
  reachable from `check` must run under `tools/offline_check.py`, which forbids process
  starts. The smoke run therefore cannot be a JUnit test or an `Exec` task.
- The default codegen mode is `EAGER`, so a filter query over the committed
  `benchmark-small` fixture compiles a Janino stage at prepare time
  (`ClientExportTest.FILTER_QUERY`).

## Goals / Non-Goals

**Goals:**
- Fix the leaks at their source rather than filtering the fat jar.
- One committed file that is the reviewed truth for the runtime closure, its reasons,
  its license sources and the jar budget; the check, the build manifest and the jar
  license packing all read it.
- No new build plugin dependency.

**Non-Goals:**
- Changing `:main`'s `installDist` layout beyond what the dependency fixes imply.
- Silencing SLF4J's "no provider" notice (it is printed by `slf4j-api` when no binding
  exists; adding a binding would add an artifact for cosmetic output).
- Publishing the jar to a repository.

## Decisions

### D1. Detach the ANTLR tool from `api` in `:parser`

`configurations.api { setExtendsFrom(extendsFrom - configurations.antlr.get()) }` in
`parser/build.gradle.kts`, with a comment naming the leak. `antlr4-runtime` stays an
`implementation` dependency. `generateGrammarSource` and `checkParserGeneration` keep
resolving the `antlr` configuration directly, so generation and its reproducibility
record are untouched.

*Alternative:* excluding the tool modules from consumers' runtime classpaths. Rejected:
it treats a symptom in every consumer and leaves the tool on `:parser`'s own compile
classpath.

### D2. Global, commented exclusions for jsr310 and commons-codec

Both are excluded from every configuration of every JVM subproject in
`LadybugJvmPlugin` (build-logic), each `exclude(group, module)` with its one-line reason
(the Arrow class that needs it and that Ladybug4j does not call). Excluding everywhere,
including test classpaths, means the whole test suite proves they are unneeded.
Lockfiles are regenerated with `--write-locks` and `verification-metadata.xml` keeps only
entries still referenced.

*Alternative:* excluding only on `:main`'s `runtimeClasspath`. Rejected: tests would keep
running with them present and could hide a real dependency.

### D3. Allowlist file: `runtime-dependencies.json` at the repository root

Beside `support-matrix.json` and `build-manifest.json`. Shape:

```json
{
  "schema": "ladybug4j.runtime-dependencies/1",
  "fat-jar-budget-bytes": 0,
  "artifacts": [
    {
      "module": "org.apache.arrow:arrow-vector",
      "version": "19.0.0",
      "license": "Apache-2.0",
      "license-source": "jar",
      "reason": "..."
    },
    {
      "module": "com.fasterxml.jackson.core:jackson-core",
      "version": "2.21.0",
      "license": "Apache-2.0 AND MIT AND BSL-1.0 AND BSD-2-Clause",
      "license-source": "jar",
      "license-texts": {
        "META-INF/LICENSE": "Apache-2.0",
        "META-INF/FastDoubleParser-LICENSE": "Apache-2.0",
        "META-INF/thirdparty-LICENSE": "LicenseRef-FastDoubleParser-thirdparty"
      },
      "reason": "..."
    }
  ]
}
```

- Sorted by `module`; `license-source` is `jar` (texts are taken from the artifact) or a
  repository path under `licenses/`.
- `license` is the artifact's SPDX license expression. It is a single id unless the jar
  ships texts under several licenses; then the optional `license-texts` map names, for
  each license file path in the jar, the SPDX id or `LicenseRef-*` that names its text.
  A license file without a map entry uses `license`, which must then be a single id.
- A root task `checkRuntimeDependencies` (plain Gradle `doLast`, `JsonSlurper` like
  `checkDependencyEdges`) resolves `:main:runtimeClasspath` external module components and
  compares `group:name:version` sets both ways, plus the per-entry field rules. It is
  wired into `check`.
- `tools/generate-build-manifest.py` copies the artifacts and the budget into a new
  `runtime-dependencies` manifest section, so `checkBuildManifest` catches drift between
  the two committed files.
- Project subprojects (`:common` … `:codegen`) are not listed; they are the product.

*Alternative:* deriving the list from the lockfile. Rejected: the lockfile is generated
and has no reasons; the point is a reviewed edit.

### D4. Fat jar with a plain Gradle `Jar` task in `:main`, no Shadow

A `fatJar` task (`archiveClassifier = "all"`, base name `ladybug4j`) in
`main/build.gradle.kts`:

- Inputs in fixed order: `:main`'s own classes/resources, then the resolved
  `runtimeClasspath` files in Gradle's resolution order (deterministic for a locked
  graph). Each external jar is added with `from(zipTree(jar))` excluding
  `module-info.class`, `META-INF/versions/*/module-info.class`, `META-INF/*.SF|*.DSA|*.RSA|*.EC`,
  `META-INF/MANIFEST.MF`, `META-INF/INDEX.LIST`, `META-INF/services/**`, and license and
  notice files.
- Shared metadata is merged by one small preparatory task, `mergeJarMetadata`, which
  reads the inputs with `java.util.zip` in the fixed order and writes
  `build/merged-metadata/`, which the `fatJar` task includes:
  - **Services:** every `META-INF/services/*` file; provider lines are kept in first-seen
    order, without duplicates or comments.
  - **License texts** (`META-INF/LICENSE*`, `META-INF/*-LICENSE`): deduplicated by
    SHA-256 of the bytes. Each distinct text is written once to
    `META-INF/licenses/<SPDX-id>.txt`, for example `Apache-2.0.txt` and `MIT.txt`. The
    SPDX id comes from the artifact's allowlist `license-texts` entry for that path, or
    else its single-id `license` field. If two distinct texts map to one SPDX id, the task
    fails naming both artifacts and paths; it never silently picks one. A license file
    with no id (no map entry and a compound `license`) also fails the task, naming the
    path.
  - **Notices** (`META-INF/NOTICE*`, `META-INF/*-NOTICE`): one combined `META-INF/NOTICE`.
    Distinct texts are deduplicated by hash. Each is written once, under a heading that
    lists the `group:name` of every artifact shipping it. Sections are sorted by their
    first artifact.

  Repository `LICENSE`, `THIRD_PARTY_NOTICES.md` and `licenses/` also go to `META-INF/`;
  vendored texts already under `licenses/` are not duplicated. `THIRD_PARTY_NOTICES.md`
  gains one row per bundled artifact naming its license file, so the deduplicated
  layout stays traceable. This saves about 31 KB compressed (eight redundant Apache-2.0
  copies) over per-artifact copies, and gives a reader one `NOTICE` instead of nine
  files.

  *Alternative:* per-artifact directories `META-INF/licenses/<group>/<name>/`. Rejected:
  this stores the same Apache-2.0 text nine times and scatters the notices.
- `duplicatesStrategy = DuplicatesStrategy.FAIL` for everything else. If the build ever
  hits a real duplicate, the fix is an explicit, commented `exclude` or `INCLUDE`-first
  rule for that path, not a blanket strategy change. This makes the duplicate policy
  explicit and reviewable.
- Reproducibility: `isPreserveFileTimestamps = false`, `isReproducibleFileOrder = true`.
- Manifest: `Main-Class: io.github.semyonsinchenko.ladybug4j.main.Launcher`,
  `Multi-Release: true`, `Add-Opens: java.base/java.nio`, `Enable-Native-Access:
  ALL-UNNAMED`, `Implementation-Version`. No `Created-By`/build-JDK attribute that would
  vary by host.
- Root `assemble` depends on `fatJar`; README's standard-commands table gains
  `./gradlew :main:fatJar`.

*Alternative:* the Shadow plugin, pinned. It handles service merging and license
relocation out of the box, but adds a plugin with its own transitive closure (ASM,
jdependency, plexus utils) to the build classpath, and its default minimization and
relocation features are exactly the ones this change forbids. Its notice transformer
also does not deduplicate license texts by content. The local implementation is about 100
lines of build script. Decided: plain `Jar`.

### D5. One required-option list in `main`, checked by `StartupValidator`

A small `RequiredJvmOptions` type in `main` (package-private constants, public read
access so change 37 can publish it through `ClientSession`) holds the ordered options:

1. `--add-modules jdk.incubator.vector` — checked via `ModuleLayer.boot()`.
2. `--enable-native-access=ALL-UNNAMED` — checked via
   `StartupValidator.class.getModule().isNativeAccessEnabled()`.
3. `--add-opens=java.base/java.nio=ALL-UNNAMED` — checked via
   `Object.class.getModule().isOpen("java.nio", StartupValidator.class.getModule())`.

`validate()` collects every missing option and throws one `StartupFailure` listing them in
list order. The probe is split from the decision (a pure method taking the three booleans)
so unit tests cover every combination in-process; the real probes are covered by the jar
smoke run. Under `java -jar` the manifest supplies options 2 and 3, so the jar smoke run
with only `--add-modules` proves the manifest attributes are effective.

This is not change 37's work: 37 publishes this list to launchers through the client
session; this change creates it because the fat jar is the first launch path where the
options can silently go missing.

### D6. Smoke run as a Gradle task using `providers.javaexec`, driver in a `smoke` source set

- A new `smoke` source set in `:main` whose compile classpath is the fat jar only (not
  `:main`'s classes). It holds one class, `FatJarSmoke`, which opens the committed
  `benchmark-small` fixture through `ClientSession`, prepares `FILTER_QUERY` with a
  parameterless stream address, runs it, imports the result through
  `Data.importArrayStream`, compares rows with hand-checked expectations, checks the
  profile for a compiled stage, closes everything and exits non-zero on any mismatch.
  Compiling against the jar alone proves the driver uses nothing else.
- `smoke` is added to `scannedSourceSets` so `NativeProcessGateTest` scans it.
- A `fatJarSmoke` task (wired into `check`) runs, in `doLast`, each step with
  `providers.javaexec` (the same mechanism `:parser` uses for ANTLR) and the toolchain's
  JDK 25 launcher:
  1. `-jar <fat jar> --version` with `--add-modules jdk.incubator.vector` → exit 0, first
     line `ladybug4j <version>`;
  2. `-jar <fat jar> --support-matrix` → exit 0, stdout equals `support-matrix.json`;
  3. `-jar <fat jar>` without `--add-modules` → exit non-zero, stderr names
     `--add-modules jdk.incubator.vector`;
  4. classpath `<fat jar>:<smoke classes>`, main `FatJarSmoke`, with the three options on
     the command line (manifest attributes do not apply to `-cp` launches) → exit 0.
- Each step is bounded: the driver installs its own wall-clock watchdog that halts the
  JVM with a named exit code, and the task passes `-XX:+ExitOnOutOfMemoryError` and a
  small `-Xmx`. A Gradle task `timeout` bounds the whole task.
- How `-jar` is expressed: `JavaExecSpec` with the jar as the single classpath entry and
  no main class, which Gradle launches as an executable jar. Task 4.1 verifies this
  first; if the pinned Gradle cannot do it, stop and escalate rather than switching to an
  `Exec`.

`java` here is the pinned JDK, the same binary every Gradle test worker already is. It is
not a native oracle binary and is not routed through `offline_check.py`.

*Alternatives:* a JUnit test that spawns `java` (forbidden by the process-start gate); an
`Exec` task (forbidden by the offline-verifier guard); adding a `query` subcommand to the
`Launcher` so `-jar` alone could run a query (new user-facing CLI surface that belongs to
the Python/TUI changes).

### D7. Size budget

After D1/D2 the jar is expected at roughly 8 MB (sum of kept jars plus project classes).
The budget in `runtime-dependencies.json` is the measured size plus 5 %, rounded up to the
next 64 KiB. `checkFatJarSize` (in `check`, after `fatJar`) fails with the measured size,
the budget, and the five largest bundled artifacts. The measured size and the
before/after runtime-closure listing go into `measurements/size.md` in this change
directory.

### D8. License texts for artifacts without bundled files

`antlr4-runtime` (BSD-3-Clause) and `flatbuffers-java` (Apache-2.0), plus Janino and
`commons-compiler` if their jars carry no text, get vendored texts under `licenses/`,
rows in `THIRD_PARTY_NOTICES.md`, and their allowlist `license-source` points there. The
existing `checkAttributionFiles` list gains the new files. The texts come from the
upstream release matching the pinned version, with the source URL recorded in
`THIRD_PARTY_NOTICES.md`.

## Risks / Trade-offs

- [A class reached only by reflection needs an excluded artifact] → the smoke run loads
  Arrow's allocation manager, Jackson-backed `Schema`, the C stream export and a Janino
  stage in a JVM that has nothing else; the whole test suite also runs without the
  excluded artifacts (D2).
- [Arrow JNI resource lost or renamed in the jar] → the jar keeps resource paths
  unchanged; step 4 of the smoke run exercises the C stream export that loads it.
- [`duplicatesStrategy = FAIL` breaks the build on a harmless duplicate] → intended; each
  resolution is a commented rule, which is the "deterministic duplicate" contract.
- [Startup validation becomes stricter for existing launch paths] → the start scripts and
  every Gradle test/JMH JVM already pass all three options; `StartupValidatorTest` covers
  each combination.
- [Fat jar adds build time to `check`] → one jar of about 8 MB plus four short JVM starts;
  bounded by the task timeout.
- [Gradle resolution order changes across Gradle versions] → order only affects which
  duplicate wins, and duplicates fail the build; the reproducibility check compares two
  builds on the same Gradle.
