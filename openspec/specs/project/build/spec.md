# build Specification

## Purpose

Defines the reproducible toolchain, pinned dependencies, standard commands, hermetic gates, licensing and
provenance records, launch checks, and the self-contained distributable jar of Ladybug4j.

## Requirements

### Requirement: Clean-checkout reproducible build
A clean checkout SHALL build and run its smoke tests on a supported host using only the checked-in Gradle wrapper (current: Gradle 9.8.1), a JDK 25 toolchain, and pinned dependencies. The build MUST NOT require the `ladybug/` native checkout, a system Gradle installation, or previously generated artifacts. The root build SHALL publish under group `io.github.semyonsinchenko` with root artifact `ladybug4j`.

#### Scenario: Clean checkout builds without the native checkout
- **WHEN** a clean checkout that does not contain the `ladybug/` native checkout runs the standard build and smoke-test commands on little-endian x86-64 Linux
- **THEN** the build succeeds, the smoke tests pass without reading any native Ladybug source tree, and the root artifact is published as `io.github.semyonsinchenko:ladybug4j`

### Requirement: Pinned and locked dependencies
Every build, test, generated-stage, Python-harness, and Python-package dependency (runtime, optional, build, and test) SHALL be pinned to an exact version recorded in the lockfiles and build manifest, and locked so repeated resolutions produce identical artifacts; Python entries also pin the hash of every distribution. Builds MUST NOT resolve dynamic versions. After dependencies have been resolved once, builds SHALL run offline.

#### Scenario: Offline rebuild after one resolution
- **WHEN** dependencies have been resolved once and a rebuild runs with network access disabled
- **THEN** the build succeeds from the local dependency cache without fetching anything

#### Scenario: Unpinned declarations rejected
- **WHEN** a build or harness configuration declares a dynamic (range, latest, or floating) dependency version, or a Python lockfile entry lacks an exact version or a distribution hash
- **THEN** the build or `check` fails naming the offending declaration or entry

### Requirement: Required JVM options at launch
Production startup SHALL check every JVM option the engine requires (today: native access for the application) against one Java-side list, and fail before any query processing with one diagnostic naming each missing option exactly as passed on the command line. On the class path the options name `ALL-UNNAMED`. On the module path native access is probed on the modules that call restricted methods (`io.github.semyonsinchenko.ladybug4j.common` and `io.github.semyonsinchenko.ladybug4j.storage`), and the diagnostic names that module-path form. The engine needs no `--add-opens`: it carries no Arrow Java. The `jdk.incubator.vector` module SHALL be optional: the published launch-options resource lists `--add-modules=jdk.incubator.vector` first, launchers pass it when the runtime has the module, and all compile, test, and generated-stage test runs enable it consistently; without it startup passes and every Vector API flavour is off. Opening a database through the public Java API SHALL run the same startup validation and fail with the `STARTUP` client code.

#### Scenario: Vector module missing from a jar launch
- **WHEN** the distributable jar is started with `java -jar` and no `--add-modules jdk.incubator.vector`
- **THEN** startup validation passes and `--version` prints the version with exit code 0

#### Scenario: Missing or all options
- **WHEN** startup validation runs on the class path without native access, and the launcher starts again with every launch option on a supported JDK 25 host
- **THEN** the first fails with one diagnostic naming `--enable-native-access=ALL-UNNAMED`; the second passes startup validation and executes vector operations through `jdk.incubator.vector`

#### Scenario: Module-path forms
- **WHEN** startup validation runs in a named module without native access
- **THEN** the diagnostic names `--enable-native-access=io.github.semyonsinchenko.ladybug4j.common,io.github.semyonsinchenko.ladybug4j.storage`

### Requirement: Platform validation before native file access
Before opening any native database, WAL, or shadow file, the system SHALL validate that it runs on little-endian x86-64 Linux/POSIX, and SHALL reject an unsupported architecture or byte order with a deterministic error and no file access.

#### Scenario: Native file on an unsupported byte order
- **WHEN** a command that opens a native file runs on a big-endian JVM
- **THEN** it fails with a deterministic unsupported-platform error before opening the file

### Requirement: Licensing and attribution
Original Ladybug4j code SHALL be dual-licensed under the Apache License 2.0 or WTFPL version 2, at the user's option (SPDX `Apache-2.0 OR WTFPL`; maintainer decision of 2026-12-26). The repository SHALL contain `LICENSE` stating the choice, both full texts as `LICENSE-APACHE` and `LICENSE-WTFPL`, and every distribution, published POM and wheel SHALL carry or name both. The repository SHALL also contain `THIRD_PARTY_NOTICES.md` plus vendored license texts covering Ladybug MIT material, openCypher Apache-2.0 material, the MIT-licensed benchmark workload, and LDBC/GDC data attribution under CC BY 4.0. Copied or adapted third-party material MUST retain its upstream notices and provenance.

#### Scenario: Attribution files present in a fresh checkout
- **WHEN** the CI attribution check runs on a clean checkout
- **THEN** `THIRD_PARTY_NOTICES.md` and every required vendored license text exist and cover all four third-party sources

### Requirement: Copied grammar provenance
Grammar inputs derived from Ladybug tag `v0.22.1` SHALL be copied into the repository, not linked as a submodule. A provenance record SHALL state the upstream URL, tag, commit, source paths, checksums, generated-versus-source status, and every Java-target modification. The Java build MUST NOT require the `ladybug/` checkout.

#### Scenario: Grammar provenance is complete
- **WHEN** the provenance record for copied grammar files is checked and compared with `scripts/antlr4/Cypher.g4` at tag `v0.22.1`
- **THEN** every copied grammar file has a recorded upstream path and checksum, every local modification is listed, the record names tag `v0.22.1`, its commit and the upstream checksum, and the copied grammar matches that file except for the listed modifications

### Requirement: Standard commands
The repository SHALL document and provide one standard command each for: build, unit/integration tests, repeated runs of one test class, formatting, committed-fixture verification, opt-in native-oracle runs, launcher distribution, JMH microbenchmarks, single-query profiling, and every later activity such as the Python package. CI and later work MUST use these commands, not ad-hoc scripts. No command run by `check` SHALL invoke a native binary.

#### Scenario: Standard commands exist and are documented
- **WHEN** a contributor follows the repository documentation
- **THEN** each listed activity has exactly one standard command that runs successfully

#### Scenario: Measurement commands are the documented ones
- **WHEN** a contributor looks up how to run microbenchmarks or profile one query
- **THEN** the documentation names `./gradlew jmh -Ppreset=<preset>` and `./gradlew :benchmark:profileQuery` as the only standard measurement commands, and no per-module or ad-hoc benchmark command is documented beside them

#### Scenario: Measurement is not part of check
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it compiles every JMH source set but runs no JMH benchmark and no query profile

### Requirement: Build manifest and jar size budget
The build SHALL emit a machine-readable manifest of the pinned versions, platform assumptions, compatibility levels, source tag, checksums and revisions listed below, the runtime dependency allowlist, and two size budgets: the jar's and its own code's (compressed bytes of the project's classes and resources). Each SHALL be a committed byte count, the measured size plus small headroom, changed only by a reviewed edit; `check` SHALL fail when either is exceeded.

#### Scenario: Manifest contents are complete
- **WHEN** the build manifest is generated
- **THEN** it lists all pinned versions, platform assumptions, compatibility levels, source tag, grammar checksums, query checksums, schema revision, benchmark revision, every allowlisted runtime artifact with its version and reason, and both size budgets, and the manifest check fails when they differ from the committed allowlist

#### Scenario: Jar size checked
- **WHEN** the built jar is larger than the recorded budget, and when it is at or below it
- **THEN** `check` fails reporting the measured size, the budget, and the largest bundled artifacts; otherwise the size check passes reporting the measured size and the budget

#### Scenario: Own code checked apart from dependencies
- **WHEN** the project's own classes and resources in the built jar compress to more bytes than the own-code budget, while the jar as a whole stays within its budget
- **THEN** `check` fails reporting the own-code size, its budget and the largest own packages

### Requirement: Smoke coverage
CI SHALL run smoke coverage for the standard build, the Arrow/FFM address-stability smoke, Vector API launch, ANTLR generation, emitted-stage access to approved helper APIs, and attribution-file presence. `check` SHALL start a bounded separate JVM of the pinned JDK on the distributable jar alone, plus a smoke driver compiled only against that jar, running the JDK `java` launcher, never a native oracle: it MUST NOT spawn `lbug_cli` or load `liblbug`.

#### Scenario: CI smoke suite covers the baseline
- **WHEN** CI runs on a push to a clean environment
- **THEN** all six smoke checks execute and must pass for the pipeline to succeed

#### Scenario: Launcher output from the jar
- **WHEN** the smoke run starts the jar with `-jar` and `--version`, then with `--support-matrix`
- **THEN** both exit zero, the first output names the build version, and the second equals the committed `support-matrix.json` without the entries of the byte-source plugins, which the jar does not carry

#### Scenario: Query with a generated stage exported through the Arrow C stream
- **WHEN** the smoke driver opens a committed fixture database, runs one filter query whose stage is emitted as a generated class, and imports the result through the Arrow C stream with a plain FFM reader, because the jar carries no Arrow library
- **THEN** the imported rows equal the hand-checked expected rows, the profile reports at least one compiled generated stage, and every exported array is released before the JVM exits

#### Scenario: Failures are reported
- **WHEN** an excluded or unlisted artifact is needed by a class the smoke run loads, or a smoke JVM does not exit within its timeout
- **THEN** the smoke run fails with the class-loading error, or is stopped and `check` fails naming the step

### Requirement: Arrow and FFM address-stability smoke
A smoke test SHALL prove, under production module flags, that engine-owned, Arrow-compatible fixed-width buffers keep identical addresses through bounded `MemorySegment` views and Vector API loads and stores, that buffers are released only after their final lease closes, and that a stage emitted through the JDK ClassFile API as a hidden class, or a versioned helper, can operate on them. It MUST NOT use `MemorySegment.ofAddress`, `ArrowBuf.memoryAddress()`, or internal Netty APIs from kernels.

#### Scenario: Address stability and ordered release
- **WHEN** the smoke allocates an engine-owned fixed-width buffer, views it through a bounded `MemorySegment`, operates on it with Vector API load/store, and closes the final lease
- **THEN** every access observed the same base address and physical release happened only after the final lease closed

#### Scenario: Emitted-stage access under production flags
- **WHEN** a stage emitted through the ClassFile API or a versioned helper runs under the production JVM flags
- **THEN** it reads and writes the engine-owned buffers through the sanctioned view without falling back to forbidden APIs

### Requirement: No native process or foreign library from compiled code
No class in a subproject's main or test output SHALL start an operating-system process or load a native library outside the running JDK, except: one sanctioned test helper that starts the running JDK's `java` for scenarios needing a fresh JVM, and the benchmark worker launcher and pinning probe (below). None SHALL start a native oracle such as `lbug_cli`. A build check run by `check` SHALL scan compiled classes and fail on any other call site.

#### Scenario: Process start or library load is rejected
- **WHEN** a main or test class other than the sanctioned child-JVM helper, the benchmark worker launcher, and the benchmark pinning probe contains a call that starts a process (`ProcessBuilder` start, `Runtime.exec`), or any class loads a native library by name or path (`System.load`, `System.loadLibrary`, the `Runtime` equivalents, `SymbolLookup.libraryLookup`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Sanctioned child JVM is allowed
- **WHEN** a test needs a fresh JVM, such as one that exits with live exports or one whose platform properties differ, and starts it through the sanctioned helper
- **THEN** the scan reports no hit for the helper, the child runs the running JDK's `java` with the published required JVM options and the test class path, and a child that does not end within its bounded wait is killed and fails the test

#### Scenario: Benchmark worker launcher starts only the running JDK
- **WHEN** the benchmark worker launcher is given a command whose program, after an optional `taskset -c <list>` prefix, is not the running JDK's `java`
- **THEN** it refuses before starting any process; a launched child or the pinning probe `taskset -c <list> true` runs under a bounded wait that stops it when it does not end in time, and the scan reports no hit for the launcher or the probe

#### Scenario: Clean tree passes
- **WHEN** `check` runs on the committed tree
- **THEN** the scan covers every subproject's main and test classes, reports how many classes it scanned, and finds no forbidden call site outside the three sanctioned ones

### Requirement: Native oracle stays out of the gates
Tasks that fetch, build, or run the native oracle, or regenerate native fixtures, SHALL NOT be dependencies of `check`, `build`, `test`, or `integrationTest`. Every fixture or manifest verifier `check` depends on SHALL run under a guard that fails on starting a process or loading a foreign library through `ctypes`; oracle identity checks that need the native binary SHALL run only in opt-in generation paths.

#### Scenario: Check task graph excludes oracle tasks
- **WHEN** the task graph of `check` is computed
- **THEN** it contains none of the fetch, native-build, fixture-generation, or native differential tasks

#### Scenario: Verifier starting a process fails
- **WHEN** a verifier run by `check` tries to start a process, including the cached `lbug_cli` with `--version`, or `check` depends on an external-command task that does not run under the guard
- **THEN** the guard stops it with a non-zero exit and a diagnostic naming the verifier and the attempted command, or the build fails before running the task and names it

#### Scenario: Cached oracle present on the machine
- **WHEN** `check` runs on a machine whose local build cache contains the oracle binary and release tarball
- **THEN** the catalog and node-scan verifiers check the tarball only by its recorded SHA-256 and never execute the binary

### Requirement: Runtime dependency allowlist
The repository SHALL commit a list of every external artifact (group, name, version) allowed on the distributable's runtime classpath, each with a non-empty reason and its license-text source. `check` SHALL fail when the resolved runtime classpath and the list differ in either direction or in version. Build-time generators and their dependencies MUST NOT reach that classpath; transitive artifacts serving only code paths Ladybug4j never calls SHALL be excluded by explicit, commented build rules.

#### Scenario: Allowlist and classpath differ
- **WHEN** a dependency change adds an external artifact to the resolved runtime classpath without an allowlist entry, an allowlisted artifact no longer appears, a resolved version differs from its entry, or an entry lacks a reason or license source
- **THEN** `check` fails naming the added artifact, the stale entry, the artifact with both versions, or the incomplete entry

#### Scenario: Only needed runtime artifacts
- **WHEN** the runtime classpath of the distributable is resolved
- **THEN** it contains `org.antlr:antlr4-runtime` and `com.google.flatbuffers:flatbuffers-java` only, so no `org.apache.arrow`, `com.fasterxml.jackson` or `org.slf4j` artifact, and none of `org.antlr:antlr4`, `org.antlr:ST4`, `org.antlr:antlr-runtime`, `com.ibm.icu:icu4j`, `org.abego.treelayout:org.abego.treelayout.core`, `com.fasterxml.jackson.datatype:jackson-datatype-jsr310` or `commons-codec:commons-codec`, and every query, export, and test that passed before the exclusions still passes

#### Scenario: Grammar generation is unchanged
- **WHEN** the parser is generated twice by the build-time ANTLR tool
- **THEN** both outputs are byte-identical and their normalized hash equals the committed generation record

### Requirement: Self-contained distributable jar
The build SHALL produce one reproducible jar, `ladybug4j-<version>-all.jar`, containing the project's runtime classes and every allowlisted artifact, with `Main-Class` set to the launcher, `Multi-Release: true`, and the `Enable-Native-Access` attribute the engine needs. Classes MUST NOT be minimized, shaded, or relocated. Module descriptors and jar signatures SHALL be dropped. Byte-source plugins (such as `s3`) SHALL NOT be bundled; the committed support matrix lists their entries, generated with every first-party module present.

#### Scenario: Jar runs with only the vector module flag
- **WHEN** the jar is started as `java --add-modules jdk.incubator.vector -jar ladybug4j-<version>-all.jar --support-matrix` on the pinned JDK, and as `java -jar ladybug4j-<version>-all.jar --version` without it
- **THEN** startup validation passes both times, and the printed matrix equals byte for byte the committed `support-matrix.json` without the entries of the byte-source plugins

#### Scenario: Deterministic assembly
- **WHEN** two bundled artifacts register providers for the same `META-INF/services` interface, two inputs carry the same non-service path, and the jar is built twice from the same tree
- **THEN** the service file lists both providers once each in a deterministic order; the build keeps the first input in a fixed classpath order or fails for a path the duplicate policy does not name; and the two jars are byte-identical

#### Scenario: Module descriptors and signatures are dropped
- **WHEN** the jar is assembled
- **THEN** it contains no `module-info.class` at any versioned or unversioned path and no jar signature files

### Requirement: Distributable jar license obligations
The distributable jar SHALL carry `LICENSE`, `THIRD_PARTY_NOTICES.md`, the vendored `licenses/` texts, each distinct license text of the bundled artifacts once, and one combined `NOTICE` holding every bundled artifact's notice content. A bundled artifact that ships no license text SHALL have a vendored text named by its allowlist entry. No license text SHALL be silently dropped.

#### Scenario: Identical license texts are stored once
- **WHEN** several bundled artifacts ship byte-identical license texts
- **THEN** the jar contains that text once, and `THIRD_PARTY_NOTICES.md` maps every bundled artifact to the license text it uses

#### Scenario: Notices are combined, not overwritten
- **WHEN** bundled artifacts ship `NOTICE` files with different contents
- **THEN** the jar's single combined `NOTICE` contains each distinct notice text once, under a heading naming the artifacts that ship it, in a deterministic order

#### Scenario: Differing license texts at one path
- **WHEN** two bundled artifacts ship license files at the same path with different contents
- **THEN** both texts are kept under distinct names, or the build fails naming the path

#### Scenario: Artifact without bundled license
- **WHEN** an allowlisted artifact's jar contains no license file
- **THEN** its allowlist entry names a vendored text under `licenses/`, that file exists, it is packed into the jar, and `THIRD_PARTY_NOTICES.md` lists the artifact

### Requirement: Python package standard commands
The build SHALL provide one standard command that vendors the distributable jar into the Python package, one that builds the wheel, and one that runs the pytest suite in an environment installed from the lockfiles against the JDK 25 toolchain. `check` SHALL run the pytest tests not marked `slow` and `slowCheck` the ones marked `slow`; both SHALL be skipped with a message naming what is missing, without failing the gate, when no CPython 3.11 or newer is available.

#### Scenario: Pytest runs in check
- **WHEN** `check` runs on a host with CPython 3.11 or newer
- **THEN** the jar is vendored, the pytest tests not marked `slow` run, and a failing one fails `check`

#### Scenario: Slow pytest tests run in the full gate
- **WHEN** `slowCheck` runs on a host with CPython 3.11 or newer
- **THEN** the pytest tests marked `slow`, such as release stress, interrupts and interpreter exit with live arrays, run, and a failing one fails `slowCheck`

#### Scenario: Python absent
- **WHEN** `check` runs on a host without a CPython 3.11 or newer interpreter
- **THEN** the pytest command is skipped with a message naming the missing interpreter and how to provide one, and every other check runs

#### Scenario: Wheel contains the jar of the tree
- **WHEN** the wheel command runs
- **THEN** it vendors the jar built from the same tree first and produces a wheel containing it

### Requirement: Python tests are bounded and hermetic
The pytest suite SHALL run under a per-test timeout and an overall timeout of its Gradle task. It SHALL use only committed fixtures, MUST NOT start `lbug_cli` or load `liblbug`, and MAY start a child process only through one sanctioned helper that runs the current Python interpreter under a bounded wait that kills a child that does not end in time.

#### Scenario: Hanging test or forbidden process
- **WHEN** a pytest test exceeds its per-test timeout, or starts a process other than through the sanctioned helper, or loads `liblbug`
- **THEN** the test fails with a timeout diagnostic naming it while the suite ends within the task's overall timeout, or the suite's guard fails it naming the attempted command or library

### Requirement: Module-path smoke
`check` SHALL start a bounded separate JVM of the pinned JDK with every project jar, the main module's runtime dependencies, and the optional Arrow Java adapter (`arrow`) with its dependencies on the module path, `--illegal-native-access=deny`, the module-path forms of the required options, and native access for `org.apache.arrow.c` and the `java.nio` opening to `org.apache.arrow.memory.core`, which the adapter's Arrow Java needs, and run a smoke driver from the class path that reads only the exported `api` package and, through `--add-exports`, the client session. It SHALL run twice: once with `codegen`, `tools`, `regex` and `jdk.incubator.vector` resolved, and once with the `codegen`, `tools` and `regex` jars left off the module path, without `jdk.incubator.vector`, and with the observable modules limited so that `jdk.jfr` is not resolved. The two Arrow transitives the build excludes (`commons-codec` and `jackson-datatype-jsr310`) SHALL be added to that module path only, because `arrow-vector`'s module descriptor requires them. A third launch SHALL run the launcher on the engine's own jars and runtime dependencies alone, with no Arrow library, without `codegen`, `tools` and `regex`, and with native access for `common` and `storage` only.

#### Scenario: Query through the public API and a generated stage on the module path
- **WHEN** the smoke driver opens the `benchmark-small` fixture through the public API with eager code generation, reads a filter query through the adapter's Arrow reader, and runs the same query through a client session
- **THEN** both row sets equal the hand-checked IDs, the session profile reports generated batches, and no export outlives its release

#### Scenario: A missing module-path option fails the smoke
- **WHEN** a module that calls restricted methods is left out of `--enable-native-access`
- **THEN** the smoke fails with the illegal-native-access error naming that module

#### Scenario: Launch without the optional modules
- **WHEN** the smoke driver runs with `codegen`, `tools`, `regex`, `jdk.incubator.vector` and `jdk.jfr` absent
- **THEN** the default options run interpreted, a generating code-generation mode is refused with `INVALID_ARGUMENT`, a regex call is refused with `LBJ-function-regex-functions`, the session profile reports no generated batch, and the one-row answers of the arithmetic and join check queries equal those of the launch with every module

#### Scenario: The engine boots without Arrow
- **WHEN** the launcher runs `inspect` on the engine's own module path, which holds no `arrow-` jar, without the tools module
- **THEN** it refuses inspection naming the tools module with exit code 2, and no illegal-native-access error occurs

### Requirement: Optional modules
The `codegen`, `tools` and `regex` (`org.safere`) modules, `jdk.incubator.vector` and `jdk.jfr` SHALL be optional at run time: `main` and every other module SHALL require them only with `requires static`, and a launch without any of them SHALL answer every query the interpreter supports with the same results. Each class that imports `jdk.incubator.vector` or `org.safere`, and each JFR event class, SHALL be reached only behind one presence check of its module, so it is never loaded without it. Execution SHALL reach code generation only through the `processor` stage-backend interface, which has an interpreter implementation that prepares no stage. Without `codegen` a database SHALL run interpreted, every generating code-generation mode SHALL fail with `INVALID_ARGUMENT` before the database opens, and the support registry SHALL leave out the codegen catalog. Without `tools` the `inspect` and `wal inspect` commands SHALL exit 2 naming the missing module, and the registry SHALL leave out the tools catalog. Without `regex` every regex call SHALL fail while binding with `LBJ-function-regex-functions`. Without `jdk.jfr` no event is created and every query runs as with JFR present and no recording.

#### Scenario: Interpreted launch
- **WHEN** a database is opened through the public API on a module path without `codegen` and with default options
- **THEN** it opens, and queries run interpreted with no generated batch in the session profile

#### Scenario: Inspection without tools
- **WHEN** the launcher runs `inspect` on a module path without `tools`
- **THEN** it exits 2 with a message naming the tools module, without opening the database

#### Scenario: Vector API absent
- **WHEN** the internal-ID hash path is switched on by option, a dense arithmetic kernel runs whole words, and a filter stage compiles a comparison flavour, all in a JVM without `jdk.incubator.vector`
- **THEN** each runs its scalar loop, no class importing `jdk.incubator.vector` is loaded, and the results equal those of a JVM with the module

#### Scenario: Regex and JFR absent
- **WHEN** a query with `=~` is prepared, and the check queries run, on a module path without `regex` and with `jdk.jfr` not resolved
- **THEN** the regex query fails while binding with `LBJ-function-regex-functions`, and the check queries return the answers of a launch with every module

### Requirement: Published module jars and BOM
Every runtime project (`common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `expression`, `processor`, `graph`, `main`, `tools`, `codegen`, `regex`, the optional Arrow Java adapter `arrow`, and the optional Bolt plugin `bolt`) SHALL publish, through one standard command, its module jar, sources jar, POM and Gradle module metadata as `io.github.semyonsinchenko:ladybug4j-<project>` to the build-local Maven repository `build/repo`, with dependency versions as resolved from the locked runtime classpath and without test fixtures. A `ladybug4j-bom` platform SHALL pin every published module and every third-party artifact of the locked runtime classpath of the main module or the Arrow adapter. Only `ladybug4j-arrow` SHALL depend on an `org.apache.arrow` artifact. The published metadata SHALL keep the build's exclusions of `commons-codec` and `jackson-datatype-jsr310`; a module-path consumer adds them back. Each module a published module requires transitively SHALL be a compile-scope dependency of its POM. `check` SHALL publish, verify these rules from the published files, resolve the BOM and version-less main and Arrow adapter modules from `build/repo`, and run the module-path smoke on the resolved module path.

#### Scenario: The BOM matches the published modules and the locked runtime
- **WHEN** a runtime project is published but missing from the BOM, a BOM pin differs from the locked runtime version of the main module or the Arrow adapter, or a module other than `ladybug4j-arrow` depends on Arrow Java
- **THEN** `check` fails naming both sets, or the module and the Arrow artifact

#### Scenario: Published coordinates boot on the module path
- **WHEN** the BOM, `ladybug4j-main` and `ladybug4j-arrow` without a version are resolved from `build/repo`
- **THEN** the resolved files contain the `main`, `arrow`, `codegen`, `tools` and `regex` jars and neither excluded Arrow transitive, and the module-path smoke driver run on them with the two transitives added answers like the module-path smoke

#### Scenario: Transitive requirements are compile dependencies
- **WHEN** a published module's descriptor requires a module transitively
- **THEN** its POM lists that module's artifact with compile scope, otherwise `check` fails naming the module and the scope found

### Requirement: Server distribution
The `server` subproject SHALL build, through one standard command, a distribution with start scripts, its runtime jars, the project license, the third-party notices, the license texts and its dependency list. It SHALL be a class-path application outside the engine's module, support and jar-budget rules: no engine module or plugin SHALL depend on it, and its runtime artifacts SHALL NOT count against `runtime-dependencies.json`. `server/server-dependencies.json` SHALL list every external artifact of its runtime classpath, sorted by module, with its version and license, and `check` SHALL fail when the resolved runtime differs from the list.

#### Scenario: A new server dependency must be listed
- **WHEN** the server's runtime classpath gains, loses or changes the version of an external artifact without the same edit to `server/server-dependencies.json`
- **THEN** `check` fails naming the artifact and the difference

### Requirement: Regex engine from the SafeRE submodule
The `regex` project SHALL compile SafeRE's main sources and resources from the `safere` git submodule, pinned to a commit of the fork that carries the thin patch `regex/provenance.yaml` lists, together with the one source file SafeRE's Maven build generates (`WorkCounterConfig` with counting disabled), and SHALL NOT keep a copy of those sources in the tree. Without the submodule sources the build SHALL fail before compiling, naming `git submodule update --init safere`. Every CI job that checks out the repository SHALL initialize that submodule, and no other submodule is required to build or test.

#### Scenario: Missing submodule
- **WHEN** the build runs on a clone where `safere/` is empty
- **THEN** it fails before compiling `regex`, and the message names `git submodule update --init safere`

#### Scenario: Built from the pinned sources
- **WHEN** the `regex` jar is built
- **THEN** it holds the module `org.safere` compiled from `safere/safere/src/main`, its `META-INF/LICENSE-Unicode.txt`, and a `WorkCounterConfig` whose counting is disabled

### Requirement: Pinned binary files
Every file of the git index that git treats as binary SHALL be listed with the SHA-256 of its staged content in `binary-files.sha256` at the repository root, one `<sha256>  <path>` line per file sorted by path. The pre-commit hooks, which CI also runs over all files, SHALL fail when a staged binary file is missing from the list, differs from its checksum, or a listed file is no longer a staged binary file, or the list is not in its sorted form, and SHALL name the files and the command that rewrites the list (`make binary-files`).

#### Scenario: A new binary file
- **WHEN** a binary file is staged that the list does not name
- **THEN** the hook fails naming it, and passes once `make binary-files` has rewritten the list and the list is staged

#### Scenario: A changed or removed binary file
- **WHEN** a listed binary file is staged with other bytes, or removed
- **THEN** the hook fails naming it as changed or no longer staged
