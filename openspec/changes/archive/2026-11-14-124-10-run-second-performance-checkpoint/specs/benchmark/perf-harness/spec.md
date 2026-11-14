# Spec Delta

## MODIFIED Requirements

### Requirement: Single JMH entry point with presets
One root command, `./gradlew jmh -Ppreset=<smoke|full|grid> [-Pinclude=<regex>] [-Pjfr=true]`, SHALL run the JMH benchmarks of every subproject that has a JMH source set, one subproject at a time. It SHALL be the only command that runs JMH. Without `-Ppreset` it SHALL use `smoke`. An unknown preset SHALL fail before any benchmark starts.

#### Scenario: Default preset is smoke
- **WHEN** `./gradlew jmh` runs without `-Ppreset`
- **THEN** every benchmark runs with the `smoke` options, and the results record `smoke` as the preset

#### Scenario: Unknown preset is rejected
- **WHEN** `./gradlew jmh -Ppreset=quick` runs
- **THEN** the build fails before any benchmark JVM starts, with a message that names `quick` and the allowed presets `smoke`, `full` and `grid`

#### Scenario: Benchmarks never run concurrently
- **WHEN** `./gradlew jmh --parallel` runs over several subprojects
- **THEN** no two benchmark JVMs run at the same time

#### Scenario: No per-module JMH command remains
- **WHEN** the tasks of every subproject are listed
- **THEN** no subproject registers its own task that runs JMH, and every existing JMH benchmark class runs through the root command with its source unchanged

### Requirement: Typed experiment dataset
A seeded generator SHALL produce the typed experiment dataset at scales `tiny`, `small`, `medium`, and `large`: one node table with a column per supported type family plus nulled variants, and one relationship table with typed properties, built with the pinned `lbug_cli` into the build cache. The manifest SHALL pin the generator parameters, the `tiny` and `small` CSV checksums, the native table counts of every scale, and each left-out type with its reason. `check` SHALL NOT build it.

#### Scenario: Deterministic generation
- **WHEN** the generator runs twice at scale `tiny`
- **THEN** both runs write byte-identical CSV files whose checksums equal the manifest's

#### Scenario: Native counts
- **WHEN** a scale is built
- **THEN** the native node and relationship counts equal the manifest's, and the database has no WAL or shadow file

#### Scenario: Type left out
- **WHEN** the native CSV reader at `v0.22.1` refuses a column type of the schema
- **THEN** the manifest records the type and the reason, and the generator and queries omit it

#### Scenario: Large scale
- **WHEN** the `large` scale is built
- **THEN** it has 50,000,000 nodes and 100,000,000 relationships, generated from the same seed and templates as the other scales

## ADDED Requirements

### Requirement: Execution series per fork
The Java runner SHALL record, per fork, the wall time of every warm-up and measured execution in order. A fork with more than 20,000 executions SHALL keep the first 10,000 and a uniform sample of the rest, and the result document SHALL say that it sampled.

#### Scenario: Warm-up curve
- **WHEN** a query runs 300 warm-up and 30 measured executions in one fork
- **THEN** the result document lists 330 times in execution order, marked warm-up or measured

#### Scenario: Long series
- **WHEN** a fork runs 50,000 executions
- **THEN** the document keeps 20,000 times, the first 10,000 complete, and records that the rest were sampled

### Requirement: Per-execution phase split
The Java runner SHALL record, per measured execution of the statement prepared in the cold phase, the time until the execute call returns, until the first result batch arrives, and until the result is drained.

#### Scenario: Split adds up
- **WHEN** a measured execution is recorded
- **THEN** its started, first-batch, and drained times are nonnegative, ascending, and the last equals the execution's wall time within the timer resolution

### Requirement: Process scheduling facts
The Java runner SHALL record per fork the voluntary and involuntary context switches, minor and major page faults, peak thread count, and safepoint count and time. A fact the platform does not provide SHALL be recorded as absent, never as zero.

#### Scenario: Platform without a source
- **WHEN** the runner runs where `/proc/self/status` does not exist
- **THEN** the context-switch and page-fault facts are absent and the run continues

### Requirement: Measurement-only engine options
The Java runner SHALL accept `--engine-option <name>=<value>` for an allowlist of existing internal settings: `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`, `join.directEnabled`, `aggregate.directorySlots`, `codegen.tieredThreshold`, and `codegen.adaptiveBatchThreshold`. It SHALL reject any other name or an invalid value before running a query, record every option set in the result document, and describe the option as for measurements only.

#### Scenario: Unknown option
- **WHEN** the runner is started with `--engine-option buffer.pool=1g`
- **THEN** it exits with an error naming the allowed options and runs no query

#### Scenario: Recorded option
- **WHEN** the runner runs with `--engine-option region.chunkBytes=1048576`
- **THEN** every process uses that chunk size and the result document's settings list the option

### Requirement: Load latency percentiles
Load mode SHALL record per query the p50, p95, p99, and p99.9 latency, and the executions per second of every 10-second window of the measurement.

#### Scenario: Throughput windows
- **WHEN** a load measurement lasts 60 seconds
- **THEN** the load document lists six windows with their executions per second, and each query's four percentiles

### Requirement: Fan-out ladder dataset
A seeded generator SHALL produce the fan-out ladder dataset: a source node table whose nodes fall into six buckets of fixed out-degree 1, 4, 16, 64, 256, and 1,024, with 2^20 relationships carrying a typed property per bucket, and a target node table, built with the pinned `lbug_cli` into the build cache. The manifest SHALL pin the generator parameters, the CSV checksums, and the native counts. `check` SHALL NOT build it.

#### Scenario: Exact out-degree
- **WHEN** the ladder is built
- **THEN** every source node of bucket `d` has exactly `d` outgoing relationships, and each bucket has 2^20 relationships

#### Scenario: Deterministic generation
- **WHEN** the generator runs twice
- **THEN** both runs write byte-identical CSV files whose checksums equal the manifest's

### Requirement: Fan-out ladder queries
The fan-out ladder SHALL have committed query files, generated from templates, with per bucket a neighbour count, an edge-property sum, an edge filter at 10 %, and a two-hop count. The manifest SHALL pin each file's SHA-256, checked offline.

#### Scenario: Edited query file
- **WHEN** a generated ladder query file is edited by hand
- **THEN** the offline check fails naming the file and telling the user to run the query generation target

### Requirement: Session idle-state record
A remote session SHALL record the CPU idle states (names and disable flags) at its start, before and after every phase, and at its end, SHALL restore the instance's initial idle states when it ends or stops, and SHALL label each cell with the idle states it ran under.

#### Scenario: Restored after a stop
- **WHEN** a session that disabled C1E and C6 is stopped by the operator
- **THEN** the next start of the kit restores the recorded initial states before any phase, and the record shows both changes

### Requirement: Grid JMH preset
The root `jmh` command SHALL accept a third fixed preset, `grid`, for parameter grids on a session instance: two forks, three warmup iterations of 1 s, five measurement iterations of 1 s, and the JMH GC profiler, with a finite timeout. An unknown preset SHALL still fail naming `smoke`, `full`, and `grid`.

#### Scenario: Grid preset options
- **WHEN** `./gradlew jmh -Ppreset=grid` runs a benchmark
- **THEN** the run record lists two forks, three 1 s warmup iterations, five 1 s measurement iterations, and the GC profiler
