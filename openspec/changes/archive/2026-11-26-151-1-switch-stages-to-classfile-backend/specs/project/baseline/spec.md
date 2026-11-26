## ADDED Requirements

### Requirement: Arrow, FFM, Vector API and emitted-stage feasibility spike
A spike SHALL prove, under production module flags, that Arrow-owned fixed-width buffers keep identical addresses through bounded `MemorySegment` views and Vector API loads and stores, that buffers are released only after their final lease closes, and that a stage emitted through the JDK ClassFile API as a hidden class, or a versioned helper, can operate on them. It MUST NOT use `MemorySegment.ofAddress`, `ArrowBuf.memoryAddress()`, or internal Netty APIs from kernels.

#### Scenario: Address stability and ordered release
- **WHEN** the spike allocates an Arrow-owned fixed-width buffer, views it through a bounded `MemorySegment`, operates on it with Vector API load/store, and closes the final lease
- **THEN** every access observed the same base address and physical release happened only after the final lease closed

#### Scenario: Emitted-stage access under production flags
- **WHEN** a stage emitted through the ClassFile API or a versioned helper runs under the production JVM flags
- **THEN** it reads and writes the Arrow-owned buffers through the sanctioned view without falling back to forbidden APIs

## MODIFIED Requirements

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

### Requirement: CI smoke coverage
CI SHALL run smoke coverage for: the standard build, the ownership/zero-copy
spike, Vector API launch, ANTLR generation, emitted-stage access to approved
helper APIs, and attribution-file presence.

#### Scenario: CI smoke suite covers the baseline
- **WHEN** CI runs on a push to a clean environment
- **THEN** all six smoke checks execute and must pass for the pipeline to succeed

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

## REMOVED Requirements

### Requirement: Arrow, FFM, and Vector API feasibility spike
**Reason**: Janino is removed; the spike proves access for a stage emitted through the ClassFile API (change 151.1).
**Migration**: Replaced by the added requirement "Arrow, FFM, Vector API and emitted-stage feasibility spike".
