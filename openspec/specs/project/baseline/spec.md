# baseline Specification

## Purpose

Establishes the reproducible toolchain, platform gates, licensing and provenance
records, pinned workload corpus, native-oracle tooling, and dependency foundation
that every later Ladybug4j change builds on and against which compatibility claims
are verified.

## Requirements

### Requirement: Clean-checkout reproducible build
A clean checkout SHALL build and run its smoke tests on a supported host using
only the checked-in Gradle wrapper (Gradle 9.8.1), a JDK 25 toolchain, and
pinned dependencies. The build MUST NOT require the `ladybug/` native checkout,
a system Gradle installation, or previously generated artifacts. The root build
SHALL publish under group `io.github.semyonsinchenko` with root artifact
`ladybug4j`.

#### Scenario: Clean checkout builds without the native checkout
- **WHEN** a clean checkout that does not contain the `ladybug/` native checkout runs the standard build and smoke-test commands on little-endian x86-64 Linux
- **THEN** the build succeeds and the smoke tests pass without reading any native Ladybug source tree

#### Scenario: Root distribution identity
- **WHEN** the root build artifact is assembled
- **THEN** it is published as `io.github.semyonsinchenko:ladybug4j`

### Requirement: Pinned and locked dependencies
Every build, test, generated-stage, Python-harness, and Python-package dependency SHALL be
pinned to an exact recorded version and locked so repeated resolutions produce
identical artifacts. Builds MUST NOT resolve dynamic versions. At least the
following MUST be pinned: Apache Arrow Java 19.0.0, ANTLR
4.13.2, test dependencies, Python harness dependencies, and the Python package's
runtime, optional, build, and test dependencies with the hash of every distribution. After dependencies
have been resolved once, builds SHALL run offline.

#### Scenario: Offline rebuild after one resolution
- **WHEN** dependencies have been resolved once and a rebuild runs with network access disabled
- **THEN** the build succeeds from the local dependency cache without fetching anything

#### Scenario: Dynamic versions rejected
- **WHEN** any build or harness configuration declares a dynamic (range, latest, or floating) dependency version
- **THEN** the build fails with a diagnostic naming the offending declaration

#### Scenario: Python lockfile without hashes rejected
- **WHEN** a Python package lockfile entry lacks an exact version or a distribution hash
- **THEN** `check` fails naming the entry

### Requirement: Vector API launch diagnostics
Production launch and all compile, test, and generated-stage integration-test
runs SHALL enable and use `jdk.incubator.vector` consistently. When the running
JVM lacks the incubator vector module or a mandatory platform requirement,
startup SHALL fail before any query processing with a diagnostic that names the
missing requirement.

#### Scenario: Launch on a JVM without the vector module
- **WHEN** the production entry point starts on a JVM where `jdk.incubator.vector` is unavailable
- **THEN** it exits with a non-zero status and an error message naming the missing module

#### Scenario: Launch on a supported JVM
- **WHEN** the production entry point starts with the documented JVM flags on a supported JDK 25 x86-64 Linux host
- **THEN** startup proceeds and vector operations execute through `jdk.incubator.vector`

### Requirement: Platform validation before native access
The system SHALL validate that it runs on little-endian x86-64 Linux/POSIX and
MUST validate architecture and byte order before opening any native database,
WAL, or shadow file. An unsupported platform or byte order SHALL be rejected
with a deterministic error and no file access.

#### Scenario: Native file on an unsupported byte order
- **WHEN** a command that opens a native file runs on a big-endian JVM
- **THEN** it fails with a deterministic unsupported-platform error before opening the file

### Requirement: Licensing and attribution
Original Ladybug4j code SHALL be licensed under WTFPL version 2. The repository
SHALL contain `THIRD_PARTY_NOTICES.md` plus vendored license texts covering
Ladybug MIT material, openCypher Apache-2.0 material, the MIT-licensed
benchmark workload, and LDBC/GDC data attribution under CC BY 4.0. Copied or
adapted third-party material MUST retain its upstream notices and provenance.

#### Scenario: Attribution files present in a fresh checkout
- **WHEN** the CI attribution check runs on a clean checkout
- **THEN** `THIRD_PARTY_NOTICES.md` and every required vendored license text exist and cover all four third-party sources

### Requirement: Copied grammar provenance
Grammar inputs derived from Ladybug tag `v0.22.1` SHALL be copied into the
repository rather than linked as a submodule. A provenance record SHALL state
the upstream URL, tag, source paths, checksums, generated-versus-source status,
and every Java-target modification. The Java build MUST NOT require the
`ladybug/` checkout.

#### Scenario: Grammar provenance is complete
- **WHEN** the provenance record for copied grammar files is checked
- **THEN** every copied grammar file has a recorded upstream path and checksum, and every local modification is listed

#### Scenario: Grammar provenance names the pinned tag
- **WHEN** the provenance record is compared with `scripts/antlr4/Cypher.g4` at tag `v0.22.1`
- **THEN** it records tag `v0.22.1`, its commit, and the upstream checksum, and the copied grammar matches that upstream file except for the listed local modifications

### Requirement: Pinned LDBC regression corpus
The canonical 30-query workload SHALL be vendored from one pinned
`prrao87/graph-benchmark-ldbc` revision. The record SHALL contain every query
ID, its exact text and checksum, the expected query ordering, the required
syntax/operators/types, schema-generation inputs, and every local change. The
corpus is a regression and profiling set, not an acceptance target. Changes
MUST NOT modify vendored query text; any local change is recorded.

#### Scenario: Query corpus checksums match the record
- **WHEN** the workload corpus is validated
- **THEN** all 30 query files exist, each matches its recorded checksum, and the recorded ordering matches the canonical benchmark order

### Requirement: Native fixture tooling
The repository SHALL provide tooling that obtains or builds the exact Ladybug
tag `v0.22.1`, verifies the tag and reported version, creates clean
checkpointed databases and WAL fixtures, and records compiler, ABI, page,
vector, and storage metadata. Produced native binaries are test/oracle tools
only and MUST NOT become Java runtime dependencies.

#### Scenario: Fixture database identity is verified
- **WHEN** the fixture tooling builds or obtains the native database generator
- **THEN** it verifies the checkout is exactly tag `v0.22.1` and fails otherwise

#### Scenario: Fixtures are reproducible
- **WHEN** the fixture tooling runs twice from the same inputs on the same platform
- **THEN** it produces identical schema and oracle-visible content, records all generator metadata, and checksum-pins every committed database and WAL artifact
- **AND** it records the expected raw-byte difference caused by the random database UUID written by Ladybug `v0.22.1` rather than claiming byte-identical generation

### Requirement: Machine-readable native-oracle runner
A minimal runner SHALL execute recorded fixture/query scripts against the
native database and capture schemas, values, nulls, errors, and ordering
metadata in a machine-readable form, committed as captured expectations for the
format, storage, and compatibility-suite tests. The runner is an explicit opt-in
tool and MUST NOT be invoked by `check`.

#### Scenario: Oracle output captures result shape and order
- **WHEN** the runner executes a recorded query against a fixture database
- **THEN** its output lists the result schema, every value with null markers, any error, and the result ordering

### Requirement: Standard commands
The repository SHALL document and provide standard commands for: build,
unit/integration tests, repeated runs of one test class, formatting,
committed-fixture verification, opt-in native-oracle runs, launcher distribution,
JMH microbenchmarks, and single-query profiling. Changes that add an activity (for
example the Python package) add its standard command. Later changes and CI MUST use
these commands rather than ad-hoc scripts. No command run by `check` SHALL invoke a
native binary.

#### Scenario: Standard commands exist and are documented
- **WHEN** a contributor follows the repository documentation
- **THEN** each listed activity has exactly one standard command that runs successfully

#### Scenario: Measurement commands are the documented ones
- **WHEN** a contributor looks up how to run microbenchmarks or profile one query
- **THEN** the documentation names `./gradlew jmh -Ppreset=<preset>` and `./gradlew :benchmark:profileQuery` as the only standard measurement commands, and no per-module or ad-hoc benchmark command is documented beside them

#### Scenario: Measurement is not part of check
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it compiles every JMH source set but runs no JMH benchmark and no query profile

### Requirement: Build manifest
The build SHALL emit a machine-readable manifest containing every pinned
version, platform assumptions, compatibility levels, the Ladybug source tag,
grammar checksums, workload and per-query checksums, schema revision,
benchmark revision, the runtime dependency allowlist, and the distributable
jar size budget.

#### Scenario: Manifest contents are complete
- **WHEN** the build manifest is generated
- **THEN** it lists all pinned versions, platform assumptions, compatibility levels, source tag, grammar checksums, query checksums, schema revision, and benchmark revision

#### Scenario: Manifest records the runtime allowlist
- **WHEN** the build manifest is generated
- **THEN** it contains every allowlisted runtime artifact with its version and reason, and the jar size budget, and the manifest check fails when they differ from the committed allowlist

### Requirement: CI smoke coverage
CI SHALL run smoke coverage for: the standard build, the ownership/zero-copy
spike, Vector API launch, ANTLR generation, emitted-stage access to approved
helper APIs, and attribution-file presence.

#### Scenario: CI smoke suite covers the baseline
- **WHEN** CI runs on a push to a clean environment
- **THEN** all six smoke checks execute and must pass for the pipeline to succeed

### Requirement: No native process or foreign library from check tests
No code compiled into a Gradle subproject's main or test output SHALL start an
operating-system process or load a native library outside the running JDK, with two
exceptions. First, a single sanctioned test helper MAY start a child of the running JDK's own
`java` executable, with the published required JVM options and the test class path,
under a bounded wait that kills a child that does not end in time. It SHALL serve only
scenarios that need a fresh JVM. Second, the benchmark runner's worker launcher MAY start a
child of the running JDK's own `java` executable, optionally restricted to a CPU list by
`taskset -c <list>`, under a bounded wait that stops a child that does not end in time, and
its pinning probe MAY run `taskset -c <list> true` under a bounded wait. Neither exception
SHALL ever start a native oracle such as `lbug_cli`. A build check run by `check` SHALL scan
the compiled classes and fail on any other such call site.

#### Scenario: Process start is rejected
- **WHEN** a main or test class other than the sanctioned child-JVM helper, the benchmark worker launcher, and the benchmark pinning probe contains a call that starts a process (`ProcessBuilder` start, `Runtime.exec`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Sanctioned child JVM is allowed
- **WHEN** a test needs a fresh JVM, such as one that exits with live exports or one that never loaded a JNI library, and starts it through the sanctioned helper
- **THEN** the scan reports no hit for the helper, the child runs the running JDK's `java`, and a child that does not end within its timeout is killed and fails the test

#### Scenario: Benchmark worker launcher starts only the running JDK
- **WHEN** the benchmark worker launcher is given a command whose program, after an optional `taskset -c <list>` prefix, is not the running JDK's `java`
- **THEN** it refuses before starting any process, and the scan reports no hit for the launcher or the pinning probe

#### Scenario: Foreign library load is rejected
- **WHEN** a main or test class contains a call that loads a native library by name or path (`System.load`, `System.loadLibrary`, the `Runtime` equivalents, `SymbolLookup.libraryLookup`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Clean tree passes
- **WHEN** `check` runs on the committed tree
- **THEN** the scan covers every subproject's main and test classes, reports how many classes it scanned, and finds no forbidden call site outside the sanctioned helper, the benchmark worker launcher, and the benchmark pinning probe

### Requirement: Offline fixture verifiers in check
Every fixture or manifest verifier that `check` depends on SHALL run without starting
any process and without loading a foreign library through `ctypes`. Verifiers SHALL run
under a guard that fails on either. Oracle identity checks that need the native binary
SHALL run only in opt-in generation paths.

#### Scenario: Verifier starting a process fails
- **WHEN** a verifier run by `check` tries to start a process, including the cached `lbug_cli` with `--version`
- **THEN** the guard stops it with a non-zero exit and a diagnostic naming the verifier and the attempted command

#### Scenario: Cached oracle present on the machine
- **WHEN** `check` runs on a machine whose local build cache contains the oracle binary and release tarball
- **THEN** the catalog and node-scan verifiers check the tarball only by its recorded SHA-256 and never execute the binary

#### Scenario: Unguarded verifier is rejected
- **WHEN** `check` depends on an external-command task that does not run under the guard
- **THEN** the build fails before running it and names the task

### Requirement: Native oracle runs are opt-in
Tasks that fetch, build, or run the native oracle, or regenerate native fixtures,
SHALL NOT be dependencies of `check`, `build`, `test`, or `integrationTest`. They run
only when named explicitly.

#### Scenario: Check task graph excludes oracle tasks
- **WHEN** the task graph of `check` is computed
- **THEN** it contains none of the fetch, native-build, fixture-generation, or native differential tasks

### Requirement: Build-time tools stay off the runtime classpath
The runtime classpath of the distributable SHALL contain only artifacts the
running engine needs. Build-time code generators and their dependencies MUST
NOT reach it, and transitive artifacts that only serve library code paths
Ladybug4j never calls SHALL be excluded by explicit, commented build rules.

#### Scenario: Parser runtime carries only the ANTLR runtime
- **WHEN** the runtime classpath of the distributable is resolved
- **THEN** it contains `org.antlr:antlr4-runtime` and none of `org.antlr:antlr4`, `org.antlr:ST4`, `org.antlr:antlr-runtime`, `com.ibm.icu:icu4j`, or `org.abego.treelayout:org.abego.treelayout.core`

#### Scenario: Grammar generation is unchanged
- **WHEN** the parser is generated twice by the build-time ANTLR tool
- **THEN** both outputs are byte-identical and their normalized hash equals the committed generation record

#### Scenario: Unused Arrow helpers are excluded
- **WHEN** the runtime classpath of the distributable is resolved
- **THEN** it contains neither `com.fasterxml.jackson.datatype:jackson-datatype-jsr310` nor `commons-codec:commons-codec`, and every query, export, and test that passed before the exclusion still passes

### Requirement: Runtime dependency allowlist
The repository SHALL commit a list of every external artifact (group, name,
version) allowed on the runtime classpath of the distributable, each with the
reason it is needed and where its license text comes from. `check` SHALL fail
when the resolved runtime classpath and the list differ in either direction.

#### Scenario: New transitive artifact is rejected
- **WHEN** a dependency change adds an external artifact to the resolved runtime classpath without adding it to the allowlist
- **THEN** `check` fails and names the added artifact

#### Scenario: Removed artifact is reported
- **WHEN** an allowlisted artifact no longer appears on the resolved runtime classpath
- **THEN** `check` fails and names the stale allowlist entry

#### Scenario: Version drift is reported
- **WHEN** a resolved runtime artifact has a version different from its allowlist entry
- **THEN** `check` fails and names the artifact with both versions

#### Scenario: Every entry carries a reason
- **WHEN** the allowlist is checked
- **THEN** an entry without a non-empty reason or without a license source fails the check

### Requirement: Self-contained distributable jar
The build SHALL produce one jar, `ladybug4j-<version>-all.jar`, containing the
project's runtime classes and every allowlisted artifact, with `Main-Class`
set to the launcher, `Multi-Release: true`, and the `Add-Opens` and
`Enable-Native-Access` manifest attributes the engine needs. Classes MUST NOT
be minimized, shaded, or relocated.

#### Scenario: Jar runs with only the vector module flag
- **WHEN** the jar is started as `java --add-modules jdk.incubator.vector -jar ladybug4j-<version>-all.jar --support-matrix` on the pinned JDK
- **THEN** startup validation passes and the printed matrix equals the committed `support-matrix.json` byte for byte

#### Scenario: Service registrations are merged
- **WHEN** two bundled artifacts register providers for the same `META-INF/services` interface
- **THEN** the jar's service file lists the providers of both, once each, in a deterministic order

#### Scenario: Duplicate entries resolve deterministically
- **WHEN** two inputs carry the same non-service path
- **THEN** the build keeps the first input in a fixed classpath order, or fails the build for a path the duplicate policy does not name, and never depends on filesystem iteration order

#### Scenario: Module descriptors and signatures are dropped
- **WHEN** the jar is assembled
- **THEN** it contains no `module-info.class` at any versioned or unversioned path and no jar signature files

#### Scenario: Jar build is reproducible
- **WHEN** the jar is built twice from the same tree
- **THEN** the two jars are byte-identical

### Requirement: Distributable jar license obligations
The distributable jar SHALL carry `LICENSE`, `THIRD_PARTY_NOTICES.md`, the
vendored `licenses/` texts, each distinct license text of the bundled
artifacts once, and one combined `NOTICE` holding every bundled artifact's
notice content. A bundled artifact that ships no license text SHALL have a
vendored text named by its allowlist entry.

#### Scenario: Identical license texts are stored once
- **WHEN** several bundled artifacts ship byte-identical license texts
- **THEN** the jar contains that text once, and `THIRD_PARTY_NOTICES.md` maps every bundled artifact to the license text it uses

#### Scenario: Notices are combined, not overwritten
- **WHEN** bundled artifacts ship `NOTICE` files with different contents
- **THEN** the jar's single combined `NOTICE` contains each distinct notice text once, under a heading naming the artifacts that ship it, in a deterministic order

#### Scenario: Differing license texts at one path
- **WHEN** two bundled artifacts ship license files at the same path with different contents
- **THEN** both texts are kept under distinct names, or the build fails naming the path, and no text is silently dropped

#### Scenario: Artifact without bundled license
- **WHEN** an allowlisted artifact's jar contains no license file
- **THEN** its allowlist entry names a vendored text under `licenses/`, that file exists, it is packed into the jar, and `THIRD_PARTY_NOTICES.md` lists the artifact

### Requirement: Distributable jar size budget
The repository SHALL record a size budget in bytes for the distributable jar.
`check` SHALL fail when the built jar exceeds it. The budget is set from the
measured size with small headroom, and raising it is a reviewed edit of the
committed value.

#### Scenario: Oversized jar fails the build
- **WHEN** the built jar is larger than the recorded budget
- **THEN** `check` fails and reports the measured size, the budget, and the largest bundled artifacts

#### Scenario: Jar within budget
- **WHEN** the built jar is at or below the recorded budget
- **THEN** the size check passes and reports the measured size and the budget

### Requirement: Startup reports every missing JVM option
Production startup SHALL check every JVM option the engine needs — the
`jdk.incubator.vector` module, native access for the application, and the
`java.base/java.nio` opening — against one Java-side list of required options,
and fail before any query processing with one diagnostic naming each missing
option exactly as it is passed on the command line.

#### Scenario: Vector module missing from a jar launch
- **WHEN** the distributable jar is started with `java -jar` and no `--add-modules jdk.incubator.vector`
- **THEN** it exits non-zero and the diagnostic names `--add-modules jdk.incubator.vector`

#### Scenario: Several options missing
- **WHEN** the launcher starts on the class path without the vector module, native access, and the `java.nio` opening
- **THEN** one diagnostic lists all three options in the order of the required-option list

#### Scenario: All options present
- **WHEN** the launcher starts with every required option
- **THEN** startup validation passes

### Requirement: Distributable jar smoke run
`check` SHALL start a bounded separate JVM of the pinned JDK on the
distributable jar alone, plus a smoke driver compiled only against that jar.
It runs the JDK `java` launcher, not a native oracle binary, and MUST NOT spawn
`lbug_cli` or load `liblbug`.

#### Scenario: Launcher output from the jar
- **WHEN** the smoke run starts the jar with `-jar` and `--version`, then with `--support-matrix`
- **THEN** both exit zero, the first output names the build version, and the second equals the committed `support-matrix.json`

#### Scenario: Query with a generated stage exported through the Arrow C stream
- **WHEN** the smoke driver opens a committed fixture database, runs one filter query whose stage is emitted as a generated class, and imports the result through the Arrow C stream
- **THEN** the imported rows equal the hand-checked expected rows, the profile reports at least one compiled generated stage, and every exported array is released before the JVM exits

#### Scenario: Missing class after exclusion
- **WHEN** an excluded or unlisted artifact is needed by a class the smoke run loads
- **THEN** the smoke run fails with the class-loading error instead of passing

#### Scenario: Smoke run is bounded
- **WHEN** a smoke JVM does not exit within its timeout
- **THEN** the run is stopped and `check` fails with a diagnostic naming the step

### Requirement: Python package standard commands
The build SHALL provide one standard command that vendors the distributable jar into the Python package, one that builds the package wheel, and one that runs the package's pytest suite in an environment installed from the lockfiles against the JDK 25 toolchain. `check` SHALL depend on the pytest command. When no CPython 3.11 or newer is available, the pytest command SHALL be skipped with a message naming what is missing, and `check` SHALL NOT fail for that reason.

#### Scenario: Pytest runs in check
- **WHEN** `check` runs on a host with CPython 3.11 or newer
- **THEN** the jar is vendored, the pytest suite runs, and a failing pytest test fails `check`

#### Scenario: Python absent
- **WHEN** `check` runs on a host without a CPython 3.11 or newer interpreter
- **THEN** the pytest command is skipped with a message naming the missing interpreter and how to provide one, and every other check runs

#### Scenario: Wheel contains the jar of the tree
- **WHEN** the wheel command runs
- **THEN** it vendors the jar built from the same tree first and produces a wheel containing it

### Requirement: Python tests are bounded and hermetic
The pytest suite SHALL run under a per-test timeout and an overall timeout of its Gradle task. It SHALL use only committed fixtures, MUST NOT start `lbug_cli` or load `liblbug`, and MAY start a child process only through one sanctioned helper that runs the current Python interpreter under a bounded wait that kills a child that does not end in time.

#### Scenario: Hanging test
- **WHEN** a pytest test exceeds its per-test timeout
- **THEN** the test fails with a timeout diagnostic naming it, and the suite continues or ends within the task's overall timeout

#### Scenario: Forbidden process
- **WHEN** a pytest test starts any process other than through the sanctioned helper, or loads `liblbug`
- **THEN** the suite's guard fails that test naming the attempted command or library

### Requirement: Repeated test runs
The build SHALL provide a per-module task that runs one selected test class, optionally one method of it, a given number of times. Each repetition SHALL run in a fresh JVM with the module's test classpath and JVM options, several repetitions SHALL run at the same time to load the machine, and each SHALL be bounded by a timeout. The task SHALL report every failed repetition and fail if any did. `check`, `build`, `test`, and `integrationTest` SHALL NOT depend on it.

#### Scenario: Every repetition is reported
- **WHEN** a test class that fails in 3 of 50 repetitions is run with a repeat count of 50
- **THEN** the task runs 50 repetitions in fresh JVMs, names the 3 failed repetitions with their first failure, and fails

#### Scenario: Missing or invalid selection
- **WHEN** the task is run without a test class, with a repeat count below 1, or with a class the module does not contain
- **THEN** it fails before starting any JVM with a message naming the expected properties

#### Scenario: Hung repetition
- **WHEN** a repetition does not finish within its timeout
- **THEN** that JVM is killed, the repetition is reported as timed out, and the remaining repetitions still run

#### Scenario: Not part of the gates
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it contains no repeated-run task

### Requirement: Steady-state allocation measurement
An allocation-budget test SHALL measure steady state: after a fixed warm-up of the measured code, a round SHALL run it for two sizes, such as `n` and `2n` calls, batches, rows, or bound nodes, and take the growth of the thread's allocated heap bytes between them, so allocation that does not grow with the units cancels out. The growth SHALL be reduced by a tolerance counted in objects, four objects of 64 bytes, which absorbs one-off allocation such as JIT deoptimization or class loading but no allocation that recurs per unit, and divided by the extra units. A test SHALL measure at most a fixed number of rounds, stopping at the first that meets the budget, with no wall-clock cap, and SHALL assert on the smallest value. On failure it SHALL report every round's value. A budget SHALL NOT be raised to absorb warm-up or measurement noise.

#### Scenario: Warm-up allocation is not counted
- **WHEN** the measured code allocates only until it is compiled, and allocates nothing afterwards
- **THEN** an allocation-budget test with a budget of 0 bytes passes

#### Scenario: Steady allocation is caught
- **WHEN** the measured code allocates 32 bytes on every call after it is compiled
- **THEN** an allocation-budget test with a budget of 0 bytes fails and reports each round's per-call value

#### Scenario: Stray objects are tolerated
- **WHEN** the measured code allocates two small objects once in every 2,000 calls and nothing otherwise
- **THEN** an allocation-budget test with a budget of 0 bytes passes

#### Scenario: Occasional steady allocation is caught
- **WHEN** the measured code allocates one 16-byte object on every eighth call
- **THEN** an allocation-budget test with a budget of 0 bytes fails

#### Scenario: No wall-clock cap
- **WHEN** an allocation-budget test runs on a slow or loaded machine
- **THEN** it measures the same warm-up and at most the same number of rounds as on a fast one, and its outcome does not depend on elapsed time

#### Scenario: Worker-thread allocation
- **WHEN** an allocation budget applies to work done on scheduler worker threads
- **THEN** the measurement counts those worker threads' allocation with the same warm-up and rounds

### Requirement: In-memory test sources
The repository SHALL provide test-only in-memory node and relationship table sources whose catalog entries are built in code, whose node columns are built from Java values with nulls, and whose adjacency is built from edge lists. Consumers SHALL reach them through the same table, scan, adjacency, and primary-key contracts that native-backed tables serve. They SHALL never write native-format bytes.

#### Scenario: Unit test states its data inline
- **WHEN** a unit test declares a node table with typed properties and a primary key, a few rows with nulls, a relationship table between two node tables, and its edges as source/destination pairs with properties
- **THEN** the test obtains a catalog snapshot and opened tables over that data without opening or creating any file that holds database content

#### Scenario: Same operators run over both sources
- **WHEN** a physical plan with a node scan, an extend, and a primary-key lookup is mapped and executed over in-memory tables
- **THEN** the plan uses the same scan, extend, and lookup operators that execute over native-backed tables, and no operator branches on which source it reads

#### Scenario: Sources stay off the production classpath
- **WHEN** the distributable jar and the runtime classpath of every subproject are inspected
- **THEN** neither contains an in-memory test source class

### Requirement: In-memory source build validation
Building an in-memory source SHALL fail deterministically, before any table is published, on input that a native database cannot hold: a property type the native read path does not support, a column whose row count differs from its table, a null or duplicate primary key, a value that does not fit its declared type, or an edge whose endpoint is not a row of the declared node table.

#### Scenario: Unsupported property type
- **WHEN** a test declares a property of a type that the native node scan does not decode
- **THEN** the build fails with a message naming the table, the property, and the type

#### Scenario: Dangling edge
- **WHEN** an edge names a destination offset beyond the destination node table's rows, or a deleted destination row
- **THEN** the build fails with a message naming the relationship table and the edge's position in its list

#### Scenario: Duplicate primary key
- **WHEN** two rows of a node table carry the same primary-key value, or one carries a null primary key
- **THEN** the build fails with a message naming the table and both row offsets, or the null row's offset

### Requirement: In-memory node scan conformance
For the same logical rows, an in-memory node table SHALL produce the same scan output as the native node table: vector layouts, rows per output batch, internal IDs, values, validity, string bytes, and the offsets skipped for deleted rows and semi-masked rows. Pushed column predicates MAY prune nothing.

#### Scenario: Node scan matches native scan of the same data
- **WHEN** the compatibility test builds an in-memory table from the native-captured rows of a committed node-scan fixture, including nulls, strings, dates, booleans, a tail batch, and deleted rows, and scans both tables with the same projected columns, ranges, and semi mask
- **THEN** every output batch of the in-memory scan equals the native batch in row count, internal IDs, values, validity bits, and string bytes

#### Scenario: Pushed predicate without pruning
- **WHEN** a node scan over an in-memory table receives pushed column predicates
- **THEN** it returns every visible, unmasked row of the range, and a filter applying the same predicates above the scan yields the same rows as over the native table

### Requirement: In-memory adjacency conformance
For the same logical edges, an in-memory relationship table SHALL produce the same extend output as the native relationship table in every stored direction: neighbor IDs, relationship IDs, properties, served parent positions, prefix offsets, rows per output batch, and the end-of-input signal. Degree and count helpers SHALL return the native values, and deleted edges SHALL be skipped as natively.

#### Scenario: Extend matches native adjacency of the same data
- **WHEN** the compatibility test builds an in-memory relationship table from the native-captured adjacency lists and relationship IDs of a committed CSR fixture with deleted edges and both stored directions, and extends both tables from the same bound batches
- **THEN** every output batch of the in-memory extend equals the native batch, and degree and count queries return equal values for every bound node

#### Scenario: Direction not stored
- **WHEN** an extend requests a direction that the relationship table's catalog entry does not store
- **THEN** the in-memory table fails with the same unsupported-feature diagnostic as the native table

### Requirement: In-memory primary-key lookup conformance
An in-memory node table with a primary key SHALL answer primary-key lookups with the visible row offset, or no row for a miss or a deleted row, as the native table does, and SHALL disclose its index access mode honestly as an index built in this process. A table declared without a primary-key index SHALL disclose that lookups fall back to a scan.

#### Scenario: Lookups match native lookups
- **WHEN** the compatibility test looks up every primary key of the node-scan fixture, keys absent from it, and keys of deleted rows in both the native and the in-memory table
- **THEN** both tables return the same offset or the same miss for every key

#### Scenario: Access mode is disclosed
- **WHEN** a plan over an in-memory table uses its primary-key index
- **THEN** the index descriptor reports an index rebuilt in this process, never a native index

### Requirement: Catalog entries built in code
A catalog built in code for a schema SHALL equal, in every field the binder, planner, and storage read, the catalog that native Ladybug writes for the same DDL: table IDs, property IDs, column IDs, logical types, default expressions, primary key, relationship endpoints, multiplicities, stored directions, and the order in which the table set stores its entries.

#### Scenario: Built catalog matches native catalog
- **WHEN** the compatibility test builds in code the schema of a committed node-scan fixture and a committed CSR fixture and reads the native catalog of each fixture
- **THEN** the entries agree on table and property names, table IDs, property and column IDs, logical types, primary keys, relationship endpoints, multiplicities, and stored directions

#### Scenario: Shared test schemas match their native catalogs
- **WHEN** the compatibility test builds in code every shared test schema that binder, planner, optimizer, or `main` tests bind against in place of a native catalog fixture (the benchmark schema and each type-family schema) and reads the native schema-only catalog of the same DDL
- **THEN** the entries agree on every field listed above, including the full logical type of every property (decimal precision and scale, list element types, struct fields, map key and value types, union members), the `NEXTVAL` default of a SERIAL property, and the stored entry order

### Requirement: Exact planner statistics for in-memory sources
Tests SHALL be able to derive planner statistics from in-memory tables: exact row counts, exact distinct counts and value ranges per column, and exact per-direction relationship counts, active bound nodes, and maximum degree. The optimizer SHALL receive them as measured statistics, never as heuristic defaults.

#### Scenario: Statistics are exact
- **WHEN** statistics are derived for an in-memory table with 5 rows, 3 distinct non-null values in a column, and a relationship whose largest adjacency list has 4 edges
- **THEN** the statistics report 5 rows, 3 distinct values, and a maximum degree of 4, and none of them is marked heuristic

### Requirement: In-memory scans meet the steady-state allocation budget
Steady-state batches of an in-memory node scan or extend SHALL allocate no Java object per row, value, or edge, so that allocation-budget tests of operators running over in-memory sources measure the operator and not the source.

#### Scenario: Scan allocation is per batch only
- **WHEN** an allocation test drains a warmed in-memory node scan and an in-memory extend over several full batches under the steady-state allocation measurement
- **THEN** the allocated bytes stay within the steady-state batch budget and do not grow with the number of rows or edges

### Requirement: Semantic module tests read no native fixtures
Classes in the test and test-fixture sources of the binder, planner, optimizer, expression, function, codegen, and processor subprojects SHALL NOT read native fixture files, except classes on a committed exception list. Each entry SHALL state the native fact the class needs and name one open-question category of the semantic oracle area. A check run by `check` SHALL enforce this.

#### Scenario: New semantic test reads a native fixture
- **WHEN** a test or test-fixture class in one of those subprojects references a file under the native fixture tree and is not on the exception list
- **THEN** `check` fails and names the class and the fixture path

#### Scenario: Exception list is explicit
- **WHEN** the check runs on the committed tree
- **THEN** it reports each excepted class with its stated reason and category, and fails if an excepted class no longer references a native fixture

#### Scenario: Entry without an open-question category
- **WHEN** an exception entry names no category, or a category that is not one of the semantic oracle area's open-question categories
- **THEN** `check` fails and names the entry

### Requirement: Permanent compatibility suite areas
The compatibility tier SHALL be bounded to a named permanent suite: format and
primitive serialization, WAL inspection, codecs, node columns, CSR, indexes,
catalog, a bounded end-to-end query set, a query execution oracle area, and a semantic oracle area. The query execution oracle area holds the native-captured result sets of `processor/pipeline-runtime`: the aggregate, distinct, order-by, recursive extend, path value, optional match, and subquery oracles; a new capture there SHALL cover a query shape whose native result is the open question, not a shape a self-contained test can state. The semantic
oracle area holds the tests that assert native-captured parser, binder, function,
expression, planner, or optimizer facts; a native-captured assertion there SHALL
cover only a case in one of its open-question categories, and every other semantic expectation
SHALL be a hand-checked value in the test source. A new test outside these areas that needs a database only
for input data SHALL use the in-memory test sources and read no native fixture.

#### Scenario: Suite membership is explicit
- **WHEN** a test class asserts native-captured expected values
- **THEN** it belongs to one named area of the permanent suite, and the end-to-end query set lists its queries

#### Scenario: Operator oracles are a named area
- **WHEN** the aggregate, distinct, order-by, recursive extend, path value, optional match, or subquery oracle tests of `processor/pipeline-runtime` assert native-captured results
- **THEN** they belong to the query execution oracle area

#### Scenario: Input-only data comes from in-memory sources
- **WHEN** a new unit or golden test class needs a database only to obtain input data
- **THEN** it builds that database from the in-memory test sources and reads no native fixture

### Requirement: Open-question categories of the semantic oracle area
The semantic oracle area SHALL admit native-captured assertions in exactly these categories: error text; null, NaN, signed-zero, and ID ordering; overflow and type-bound casts; input and value text; bit-exact floating results; hash values of native index probes; native defaults (estimates, plans, pass order); and native outcomes recorded beside a `beyond-native` divergence.

#### Scenario: Plain truth table is hand-checked
- **WHEN** a test asserts results that follow from the specification without a native question, such as the three-valued truth table of `AND` or `IS NULL` over ordinary values
- **THEN** its expected values are written in the test source, and the test reads no native fixture for them

#### Scenario: Native edge outcome stays captured
- **WHEN** a test asserts the result or error text of an operation at a type bound, at a NaN or signed zero, or on input text native accepts or rejects
- **THEN** it may read the native-captured expectation, and its exception entry names the matching category

#### Scenario: Native default guard stays captured
- **WHEN** a test pins a native default that the specification allows Ladybug4j to depart from, such as a cardinality estimate or a recorded native plan used as a no-worse-than-native guard
- **THEN** it may read the native capture under the native-default category, and a change that departs from the default updates the test in that change

### Requirement: Main module tests read native fixtures only for the compatibility suite or a storage reason
Classes in the test sources of `main` SHALL NOT read native fixture files, directly or through a shared test helper, except classes on a committed list. Each entry SHALL name either its permanent-suite area and the native fact it asserts, or a storage reason: real pages, the database or client API over a real file, an on-disk native index, or native decode inside a measured path. Data volume alone is not a storage reason. A check run by `check` SHALL enforce this.

#### Scenario: New main test reads a native fixture
- **WHEN** a `main` test class references a file under the native fixture tree, or calls a test helper that opens one, and is not on the list
- **THEN** `check` fails and names the class and the fixture path or helper

#### Scenario: Listed main reader names its area or reason
- **WHEN** the check runs on the committed tree
- **THEN** it reports each listed `main` class with its area or storage reason, fails on an entry that names neither a permanent-suite area nor a storage reason, and fails if a listed class no longer reads a native fixture

#### Scenario: Helper reach is visible
- **WHEN** a shared `main` test helper offers both native-fixture access and fixture-free utilities
- **THEN** the native-fixture access is reachable only through names the check recognizes, so a class that uses only the fixture-free utilities is not counted as a reader

#### Scenario: Volume comes from in-memory sources
- **WHEN** a `main` test needs many rows or edges only to reach a size-dependent behaviour, such as the adaptive switch to generated stages, and asserts no page, file, or native-index fact
- **THEN** it builds that volume from the in-memory test sources and is not on the list

### Requirement: Forced interleavings in concurrency and allocation tests
A test that checks cancellation, scheduling, memory budgets, eviction, or an allocation budget SHALL pass 50 consecutive repetitions of the repeated-run command under its parallel load. It SHALL force any interleaving it asserts on through a test hook or latch, SHALL NOT assert an ordering the specification does not promise, and SHALL accept every outcome the specification allows for a race.

#### Scenario: Interleaving forced, not hoped for
- **WHEN** a test asserts that a specific race window was exercised
- **THEN** it reaches that window through a hook or latch on every run, not by polling for a chance interleaving

#### Scenario: Outcome set
- **WHEN** a race may end in either of two outcomes the specification allows
- **THEN** the test accepts both, and each test that asserts one specific outcome forces it through a hook or latch

#### Scenario: Repeated under load
- **WHEN** a concurrency, memory-budget, eviction, or allocation test is run with a repeat count of 50 while the machine runs a full parallel `check`
- **THEN** all 50 repetitions pass

### Requirement: Allocation tests run serially after the module tests
Every test that asserts an allocation budget SHALL carry the JUnit tag `allocation`. Each module's `test` task SHALL exclude that tag. A dedicated `allocationTest` task of each module SHALL run the tagged tests with the classpath, JVM arguments, system properties and inputs of the module's `test` task, after that `test` task, and one test JVM at a time across the whole build. `check` SHALL depend on every `allocationTest` task, and the `Makefile` SHALL provide `make allocation-test`.

#### Scenario: Excluded from the module tests
- **WHEN** a module's `test` task runs
- **THEN** it runs no test tagged `allocation`

#### Scenario: Serial after the module tests
- **WHEN** `check` runs with parallel project execution
- **THEN** each `allocationTest` task starts after its module's `test` task, and no two `allocationTest` tasks run at the same time

#### Scenario: Part of the gate
- **WHEN** an allocation-budget test fails
- **THEN** `check` fails

### Requirement: Timeout tests on an injected clock
A test of a timeout SHALL drive the timeout through a clock injected into the code under test where that code can take one, and SHALL NOT assert that the timeout fired no earlier or no later than a wall-clock window.

#### Scenario: Timeout without a wall-clock window
- **WHEN** a test checks that a bounded wait gives up after its configured timeout
- **THEN** it advances the injected clock past the timeout and asserts the outcome, with no assertion on elapsed wall-clock time

### Requirement: Bounded test task timeouts
Every Gradle `Test` task SHALL carry a finite timeout: twenty minutes unless the module sets its own. A test task that exceeds it SHALL fail.

#### Scenario: Every test task is bounded
- **WHEN** the task graph of `check` is computed
- **THEN** every `Test` task in it has a finite timeout

### Requirement: Garbage-collection checks outside the gates
A test whose assertion needs the garbage collector to clear a reference SHALL carry the JUnit tag `gc` and SHALL run only in the module's `gcTest` task, which `check`, `build`, `test`, and `integrationTest` do not reach. The behavior it covers SHALL also have a structural test in `check` that asserts the reference is no longer held.

#### Scenario: Not part of the gates
- **WHEN** the task graph of `check`, `build`, `test`, or `integrationTest` is computed
- **THEN** it contains no `gcTest` task and runs no test tagged `gc`

### Requirement: Arrow, FFM, Vector API and emitted-stage feasibility spike
A spike SHALL prove, under production module flags, that Arrow-owned fixed-width buffers keep identical addresses through bounded `MemorySegment` views and Vector API loads and stores, that buffers are released only after their final lease closes, and that a stage emitted through the JDK ClassFile API as a hidden class, or a versioned helper, can operate on them. It MUST NOT use `MemorySegment.ofAddress`, `ArrowBuf.memoryAddress()`, or internal Netty APIs from kernels.

#### Scenario: Address stability and ordered release
- **WHEN** the spike allocates an Arrow-owned fixed-width buffer, views it through a bounded `MemorySegment`, operates on it with Vector API load/store, and closes the final lease
- **THEN** every access observed the same base address and physical release happened only after the final lease closed

#### Scenario: Emitted-stage access under production flags
- **WHEN** a stage emitted through the ClassFile API or a versioned helper runs under the production JVM flags
- **THEN** it reads and writes the Arrow-owned buffers through the sanctioned view without falling back to forbidden APIs
