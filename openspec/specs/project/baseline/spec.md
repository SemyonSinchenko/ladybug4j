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
Every build, test, generated-stage, and Python-harness dependency SHALL be
pinned to an exact recorded version and locked so repeated resolutions produce
identical artifacts. Builds MUST NOT resolve dynamic versions. At least the
following MUST be pinned: Apache Arrow Java 19.0.0, Janino 3.1.12, ANTLR
4.13.2, test dependencies, and Python harness dependencies. After dependencies
have been resolved once, builds SHALL run offline.

#### Scenario: Offline rebuild after one resolution
- **WHEN** dependencies have been resolved once and a rebuild runs with network access disabled
- **THEN** the build succeeds from the local dependency cache without fetching anything

#### Scenario: Dynamic versions rejected
- **WHEN** any build or harness configuration declares a dynamic (range, latest, or floating) dependency version
- **THEN** the build fails with a diagnostic naming the offending declaration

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
Grammar inputs derived from Ladybug tag `v0.21.1` SHALL be copied into the
repository rather than linked as a submodule. A provenance record SHALL state
the upstream URL, tag, source paths, checksums, generated-versus-source status,
and every Java-target modification. The Java build MUST NOT require the
`ladybug/` checkout.

#### Scenario: Grammar provenance is complete
- **WHEN** the provenance record for copied grammar files is checked
- **THEN** every copied grammar file has a recorded upstream path and checksum, and every local modification is listed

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
tag `v0.21.1`, verifies the tag and reported version, creates clean
checkpointed databases and WAL fixtures, and records compiler, ABI, page,
vector, and storage metadata. Produced native binaries are test/oracle tools
only and MUST NOT become Java runtime dependencies.

#### Scenario: Fixture database identity is verified
- **WHEN** the fixture tooling builds or obtains the native database generator
- **THEN** it verifies the checkout is exactly tag `v0.21.1` and fails otherwise

#### Scenario: Fixtures are reproducible
- **WHEN** the fixture tooling runs twice from the same inputs on the same platform
- **THEN** it produces identical schema and oracle-visible content, records all generator metadata, and checksum-pins every committed database and WAL artifact
- **AND** it records the expected raw-byte difference caused by the random database UUID written by Ladybug `v0.21.1` rather than claiming byte-identical generation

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
unit/integration tests, formatting, committed-fixture verification, opt-in
native-oracle runs, launcher distribution, JMH microbenchmarks, and single-query
profiling. Changes that add an activity (for example the Python package) add its
standard command. Later changes and CI MUST use these commands rather than ad-hoc
scripts. No command run by `check` SHALL invoke a native binary.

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
grammar checksums, workload and per-query checksums, schema revision, and
benchmark revision.

#### Scenario: Manifest contents are complete
- **WHEN** the build manifest is generated
- **THEN** it lists all pinned versions, platform assumptions, compatibility levels, source tag, grammar checksums, query checksums, schema revision, and benchmark revision

### Requirement: Arrow, FFM, and Vector API feasibility spike
A spike SHALL prove, under production module flags, that Arrow-owned
fixed-width buffers retain identical addresses through bounded
`MemorySegment` views and Vector API load/store operations, that buffers are
released only after their final lease closes, and that a Janino-compiled stage
or versioned helper can operate on them. The spike MUST NOT use
`MemorySegment.ofAddress`, `ArrowBuf.memoryAddress()`, or internal Netty APIs
directly from kernels.

#### Scenario: Address stability and ordered release
- **WHEN** the spike allocates an Arrow-owned fixed-width buffer, views it through a bounded `MemorySegment`, operates on it with Vector API load/store, and closes the final lease
- **THEN** every access observed the same base address and physical release happened only after the final lease closed

#### Scenario: Janino access under production flags
- **WHEN** a Janino-compiled stage or versioned helper runs under the production JVM flags
- **THEN** it reads and writes the Arrow-owned buffers through the sanctioned view without falling back to forbidden APIs

### Requirement: CI smoke coverage
CI SHALL run smoke coverage for: the standard build, the ownership/zero-copy
spike, Vector API launch, ANTLR generation, Janino access to approved helper
APIs, and attribution-file presence.

#### Scenario: CI smoke suite covers the baseline
- **WHEN** CI runs on a push to a clean environment
- **THEN** all six smoke checks execute and must pass for the pipeline to succeed

### Requirement: Test tier inventory
Every JUnit test class in the repository SHALL be classified as exactly one tier:
`unit` (self-contained data, hand-checked expectations), `golden` (Java-produced
snapshot), or `compatibility` (native-captured expectations). For each class the
inventory SHALL record the native fixture files it reads, or none, and why it needs
them.

#### Scenario: Every test class is classified once
- **WHEN** the inventory is checked against the test sources of every Gradle subproject
- **THEN** each test class appears exactly once with one tier and its fixture dependencies, and no listed class is missing from the sources

#### Scenario: Fixture dependency is explained
- **WHEN** an inventory row names a native fixture file
- **THEN** the row states what the test takes from that fixture: native-captured expected values, or only a native-built database to run against

### Requirement: Permanent compatibility suite
The compatibility tier SHALL be bounded to a named permanent suite: format and
primitive serialization, WAL inspection, codecs, node columns, CSR, indexes,
catalog, a bounded end-to-end query set, and a semantic oracle area. Tests outside
these areas that depend on native fixtures only for a database to run against SHALL be
marked for migration to in-memory test sources.

#### Scenario: Suite membership is explicit
- **WHEN** the inventory lists the compatibility tier
- **THEN** every compatibility test class belongs to one named area of the permanent suite, and the end-to-end query set lists its queries

#### Scenario: Migration targets are marked
- **WHEN** a unit or golden test class reads a native-built database only to obtain input data
- **THEN** the inventory marks it as a migration target for the in-memory test sources and names the fixture it would stop reading

### Requirement: Semantic oracle area
The semantic oracle area of the compatibility suite SHALL hold the test classes that
assert native-captured parser, binder, function, expression, planner, or optimizer
facts. Every class in it SHALL be marked for review by the semantic-test migration,
which keeps native-captured assertions only where native behavior is the open question,
such as error text, null ordering, and overflow.

#### Scenario: Semantic oracle classes are marked for review
- **WHEN** a compatibility test class asserts native-captured parser, binder, function, expression, planner, or optimizer facts
- **THEN** the inventory places it in the semantic oracle area and marks it for review by the semantic-test migration

### Requirement: No native process or foreign library from check tests
No code compiled into a Gradle subproject's main or test output SHALL start an
operating-system process or load a native library outside the running JDK. A build
check run by `check` SHALL scan the compiled classes and fail on any such call site.

#### Scenario: Process start is rejected
- **WHEN** a main or test class contains a call that starts a process (`ProcessBuilder` start, `Runtime.exec`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Foreign library load is rejected
- **WHEN** a main or test class contains a call that loads a native library by name or path (`System.load`, `System.loadLibrary`, the `Runtime` equivalents, `SymbolLookup.libraryLookup`)
- **THEN** `check` fails and names the class, method, and forbidden call

#### Scenario: Clean tree passes
- **WHEN** `check` runs on the committed tree
- **THEN** the scan covers every subproject's main and test classes, reports how many classes it scanned, and finds no forbidden call site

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
