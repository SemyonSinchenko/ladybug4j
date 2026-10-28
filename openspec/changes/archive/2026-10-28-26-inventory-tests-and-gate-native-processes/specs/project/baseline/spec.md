# Spec Delta

## ADDED Requirements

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
