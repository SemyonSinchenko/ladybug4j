# Spec Delta

## MODIFIED Requirements

### Requirement: Session noise calibration
A session SHALL run a fixed noise calibration at its start, middle, and end: one fixed JMH benchmark and one fixed native query, each with enough runs for its median and spread. When the first calibration fails the noise rule, an attended session SHALL stop before any measured phase, record why, and not resume on its own; an unattended profile SHALL repeat it once after a fixed wait and, if it fails again, record why, label the session not stable, and continue.

#### Scenario: Unstable instance
- **WHEN** the first calibration fails the noise rule in an attended session
- **THEN** the session stops before any measured phase and records why

#### Scenario: Stopped session is not resumed
- **WHEN** the session script is started again after it stopped on the noise rule
- **THEN** it reports the recorded reason and runs no phase

#### Scenario: Unstable instance in an unattended profile
- **WHEN** the first calibration and its repetition both fail the noise rule in an unattended profile
- **THEN** the session records why, marks itself not stable so every number it records is labelled noisy, and continues with the next phase

## ADDED Requirements

### Requirement: Session profiles with a drop order
The session kit SHALL support named profiles. A profile fixes its phase list in order, a bound for every phase, a total session bound, a drop order, and the phases that are never dropped. Before each phase, when the remaining bounds of the pending phases exceed the remaining session time, the session SHALL drop pending phases or phase parts in the profile's drop order until they fit, and SHALL record every drop.

#### Scenario: Budget runs short
- **WHEN** a profile's pending bounds exceed the remaining session time before a phase
- **THEN** the first pending item of the drop order is dropped and recorded, and the session repeats the check before it starts the phase

#### Scenario: Protected phases
- **WHEN** the drop order is exhausted and the pending phases still do not fit
- **THEN** the phases marked never-dropped still run, each under its own bound

#### Scenario: Profile consistency
- **WHEN** the kit's offline check reads a profile
- **THEN** every phase in its drop order and never-dropped list exists in its phase list, and no phase is in both

### Requirement: Baseline trees in a session
A session MAY measure earlier committed trees beside the synced tree. A baseline tree SHALL be made from a committed commit with a read-only export, built on the instance from that export, and SHALL use the synced tree's datasets, query files, and kit. The session SHALL record each tree's commit and benchmark jar SHA-256, and SHALL compare trees only within one session on one instance.

#### Scenario: Baseline tree recorded
- **WHEN** a session builds baseline trees
- **THEN** its results hold, per tree, the commit and the SHA-256 of the benchmark jar every cell of that tree used

#### Scenario: Baseline tree fails to build
- **WHEN** a baseline tree's build fails
- **THEN** the session records the failure, every cell of that tree is reported as skipped, and the remaining phases run

### Requirement: Same-session native cross-check
When a dataset has no committed native capture for a query, every Ladybug4j cell for that query SHALL be compared with the same session's native cell for that query on the same dataset by row count and order-insensitive checksum. A disagreement SHALL exclude the Ladybug4j cell from every timing table and SHALL be listed in the report.

#### Scenario: SF1 disagreement
- **WHEN** an LDBC SF1 query's Ladybug4j checksum differs from the native cell of the same session
- **THEN** the report lists the query, both checksums and row counts, and the Ladybug4j cell appears in no timing table

#### Scenario: No native cell
- **WHEN** a dataset has no committed capture for a query and the session has no native cell for it
- **THEN** the report marks the Ladybug4j cell as unchecked, and it appears in no table a decision may rest on

### Requirement: Memory facts per query and mode
Per query and mode, the benchmark result document SHALL hold a `memory` object: the fork's peak resident set size, the heap bytes allocated by all threads per measured execution, the garbage collection count and time during the measured executions, and the engine's native memory high-water mark when the public API exposes it, otherwise null. The sampling SHALL happen outside every timed execution.

#### Scenario: Memory facts recorded
- **WHEN** a supported query runs in one mode over the committed fixture database
- **THEN** its result holds a peak resident set size greater than zero and a nonnegative heap allocation per execution, GC count, and GC time

#### Scenario: Sampling outside the timed window
- **WHEN** measured executions run
- **THEN** no memory sampling happens between the start of an execution and the release of its result

### Requirement: Per-fork flight recordings
With a recording directory, the runner SHALL start every fork with a flight recording using the JDK `profile` settings and the project's event settings, written to one file per fork named by query, mode, and fork index. The result document SHALL mark the run as recorded, and a recorded run's timings SHALL NOT be used in a timing comparison.

#### Scenario: Recorded run
- **WHEN** one query runs in two modes with one fork and a recording directory
- **THEN** the directory holds two recordings named by query and mode, each containing the project's query events, and the document marks the run as recorded

#### Scenario: Recording directory missing
- **WHEN** the recording directory cannot be created or written
- **THEN** the runner exits with code 2 naming the directory, and no JVM is forked

### Requirement: LDBC execution benchmark parameters
The LDBC execution JMH benchmark SHALL take the query name from any LDBC regression query, the execution mode as a parameter (`interpreted`, `eager`, `tiered`, `adaptive`), and the database from a system property, so the same benchmark measures any pinned LDBC scale.

#### Scenario: Mode parameter
- **WHEN** the benchmark runs one query with mode `eager`
- **THEN** the database is opened with eager compilation, and the query's eligible regions run generated

#### Scenario: Other scale
- **WHEN** the database property names an LDBC SF1 database
- **THEN** the benchmark opens that database, and a missing file fails the trial naming the path

### Requirement: Typed experiment dataset
A seeded generator SHALL produce the typed experiment dataset at scales `tiny`, `small`, and `medium`: one node table with a column per supported type family plus nulled variants, and one relationship table with typed properties, built with the pinned `lbug_cli` into the build cache. The manifest SHALL pin the generator parameters, the `tiny` and `small` CSV checksums, the native table counts, and each left-out type with its reason. `check` SHALL NOT build it.

#### Scenario: Deterministic generation
- **WHEN** the generator runs twice at scale `tiny`
- **THEN** both runs write byte-identical CSV files whose checksums equal the manifest's

#### Scenario: Native counts
- **WHEN** a scale is built
- **THEN** the native node and relationship counts equal the manifest's, and the database has no WAL or shadow file

#### Scenario: Type left out
- **WHEN** the native CSV reader at `v0.22.1` refuses a column type of the schema
- **THEN** the manifest records the type and the reason, and the generator and queries omit it

### Requirement: Typed experiment queries
The typed experiment's query files SHALL be generated from committed templates, one per scale, covering per included column the shapes scan, filter at 1 %, 10 % and 50 %, deep predicate, aggregate, group by, top-k, distinct, extend with an edge filter, and nested access, wherever native `v0.22.1` binds the shape for the type. Filter thresholds SHALL come from the generator. The manifest SHALL pin each file's SHA-256, checked offline.

#### Scenario: Known selectivity
- **WHEN** the `filter-10` query of the long string column runs on any scale
- **THEN** its count equals 10 % of the node count exactly, because that column starts with the zero-padded row ID; the numeric and temporal filters select their fraction of a uniform range

#### Scenario: Edited query file
- **WHEN** a generated query file is edited by hand
- **THEN** the offline check fails naming the file and telling the user to run the query generation target
