# Spec Delta

## ADDED Requirements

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
- **WHEN** the smoke driver opens a committed fixture database, runs one filter query whose stage is compiled by Janino, and imports the result through the Arrow C stream
- **THEN** the imported rows equal the hand-checked expected rows, the profile reports at least one compiled generated stage, and every exported array is released before the JVM exits

#### Scenario: Missing class after exclusion
- **WHEN** an excluded or unlisted artifact is needed by a class the smoke run loads
- **THEN** the smoke run fails with the class-loading error instead of passing

#### Scenario: Smoke run is bounded
- **WHEN** a smoke JVM does not exit within its timeout
- **THEN** the run is stopped and `check` fails with a diagnostic naming the step

## MODIFIED Requirements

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
