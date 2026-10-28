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
native-oracle runs, and launcher distribution. Changes that add an activity
(for example measurement or the Python package) add its standard command. Later
changes and CI MUST use these commands rather than ad-hoc scripts. No command
run by `check` SHALL invoke a native binary.

#### Scenario: Standard commands exist and are documented
- **WHEN** a contributor follows the repository documentation
- **THEN** each listed activity has exactly one standard command that runs successfully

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
