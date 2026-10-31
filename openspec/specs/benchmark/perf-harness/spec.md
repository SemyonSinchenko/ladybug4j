# perf-harness Specification

## Purpose

Provides the bounded, reproducible measurement harness that later SIMD, codegen, and
operator decisions rest on: JMH microbenchmarks with fixed presets, JFR events that
attribute query time to prepare phases, pipelines, workers, and morsels, and a
single-query profile command.

## Requirements

### Requirement: Single JMH entry point with presets
One root command, `./gradlew jmh -Ppreset=<smoke|full> [-Pinclude=<regex>] [-Pjfr=true]`, SHALL run the JMH benchmarks of every subproject that has a JMH source set, one subproject at a time. It SHALL be the only command that runs JMH. Without `-Ppreset` it SHALL use `smoke`. An unknown preset SHALL fail before any benchmark starts.

#### Scenario: Default preset is smoke
- **WHEN** `./gradlew jmh` runs without `-Ppreset`
- **THEN** every benchmark runs with the `smoke` options, and the results record `smoke` as the preset

#### Scenario: Unknown preset is rejected
- **WHEN** `./gradlew jmh -Ppreset=quick` runs
- **THEN** the build fails before any benchmark JVM starts, with a message that names `quick` and the allowed presets `smoke` and `full`

#### Scenario: Benchmarks never run concurrently
- **WHEN** `./gradlew jmh --parallel` runs over several subprojects
- **THEN** no two benchmark JVMs run at the same time

#### Scenario: No per-module JMH command remains
- **WHEN** the tasks of every subproject are listed
- **THEN** no subproject registers its own task that runs JMH, and every existing JMH benchmark class runs through the root command with its source unchanged

### Requirement: Preset scope
The `smoke` preset SHALL use one fork, two warmup iterations of 1 s, and three measurement iterations of 1 s. The `full` preset SHALL use at least three forks and longer warmup and measurement; it is maintainer-run. Both presets SHALL attach the JMH GC profiler, and each subproject's run SHALL carry a finite timeout.

#### Scenario: Smoke options
- **WHEN** a benchmark runs under the `smoke` preset
- **THEN** its JMH result records 1 fork, 2 warmup iterations of 1 s, 3 measurement iterations of 1 s, and GC profiler secondary metrics including allocation per operation

#### Scenario: Run exceeds its timeout
- **WHEN** a subproject's benchmark run exceeds the preset's timeout
- **THEN** the run is stopped and the command fails, naming the subproject

### Requirement: Benchmark selection
`-Pinclude=<regex>` SHALL select benchmarks by the JMH include regular expression across all subprojects. Subprojects with no matching benchmark SHALL be skipped. A regex that matches no benchmark in any subproject SHALL fail the command.

#### Scenario: Include selects across subprojects
- **WHEN** `./gradlew jmh -Pinclude=StringKernel` runs
- **THEN** only the `function` subproject's matching benchmarks run, and no benchmark JVM starts for other subprojects

#### Scenario: Include matches nothing
- **WHEN** `./gradlew jmh -Pinclude=NoSuchBenchmark` runs
- **THEN** the command fails with a message naming the regex, and no benchmark JVM starts

### Requirement: Recorded JMH results
Each `jmh` invocation SHALL write its results under `build/perf/<timestamp>/` of the root project: one JMH JSON result file per subproject that ran, and one run record. The run record SHALL state the preset, include regex, JMH options, JDK vendor and version, JVM flags, CPU model, logical CPU count, operating system, and start time. Earlier result directories SHALL NOT be overwritten.

#### Scenario: Run record is complete
- **WHEN** a `smoke` run of one benchmark completes
- **THEN** its result directory holds that subproject's JMH JSON and a run record naming `smoke`, the include regex, the JMH options, the JDK, the JVM flags, the CPU model and count, the operating system, and the start time

#### Scenario: Repeated runs keep earlier results
- **WHEN** two `jmh` runs complete one after the other
- **THEN** each has its own result directory and the first directory is unchanged

### Requirement: Optional JFR profiling of benchmarks
With `-Pjfr=true`, every benchmark fork SHALL also record a JFR recording into the run's result directory, with the Ladybug4j events enabled. Without it, no JFR recording SHALL be made.

#### Scenario: JFR output per benchmark
- **WHEN** `./gradlew jmh -Ppreset=smoke -Pinclude=PipelineBenchmark -Pjfr=true` runs
- **THEN** the result directory contains one JFR recording per benchmark and parameter combination, and each recording contains Ladybug4j query events

### Requirement: Query and prepare events
Every statement preparation SHALL emit one JFR event per prepare phase — parse, bind, statistics, plan, optimize, physical mapping, and code generation preparation — with its duration and a statement ID. Every execution SHALL emit one query event with an execution ID, the statement ID, the worker count, the result row count, and copied bytes per copy reason.

#### Scenario: Prepare phases are attributed
- **WHEN** a query is prepared and executed once while a recording with Ladybug4j events is active
- **THEN** the recording holds exactly one event for each of the seven prepare phases with the same statement ID, and one query event whose statement ID matches them and whose row count equals the result's row count

#### Scenario: Failed preparation
- **WHEN** binding fails for a query while a recording is active
- **THEN** the recording holds the parse and bind phase events, the bind event is marked failed, and no later phase or query event exists for that statement

### Requirement: Code generation events
Every region compilation request SHALL emit one JFR event with the region, the cache outcome (hit, miss, or timeout), whether the region runs generated or scalar, and the render and compile times.

#### Scenario: Cache miss then hit
- **WHEN** the same query is prepared twice in eager mode on one database while a recording is active
- **THEN** each eligible region has a miss event for the first preparation and a hit event for the second, and only the miss events report a nonzero compile time

### Requirement: Pipeline, worker, and morsel events
Execution SHALL emit one JFR event per pipeline task, one per worker run of that task, and one per morsel a source claims. Morsel events SHALL carry the source's output rows, the rows reaching the sink, bytes decoded, pages pinned, and copied bytes per copy reason, all from worker-local counters. Per-operator counters SHALL be emitted once per morsel and operator.

#### Scenario: Morsel events match the profile
- **WHEN** a scan–extend–result plan executes with several workers while a recording is active
- **THEN** the number of morsel events equals the profile's morsel count for the source, and the per-operator output rows summed over morsel events equal the profile's output rows of each operator

#### Scenario: Morsel events of an early stop
- **WHEN** a plan whose workers stop before their source is exhausted, a distinct capped by a limit or a streaming pipeline below a `LIMIT`, executes with one and with several workers while a recording is active
- **THEN** each worker's last claimed morsel has its morsel event and its per-operator events, and the morsel events still match the profile as in "Morsel events match the profile"

#### Scenario: Event granularity
- **WHEN** a plan executes while a recording is active
- **THEN** no Ladybug4j event is emitted per row or per batch, and the event count is bounded by queries, phases, regions, pipelines, workers, and morsels times operators

#### Scenario: Events are correlated
- **WHEN** two queries execute one after the other while a recording is active
- **THEN** every pipeline, worker, morsel, and operator event carries the execution ID of the query that produced it

### Requirement: Disabled events cost nothing on hot paths
When no recording enables the Ladybug4j events, execution SHALL allocate nothing per morsel or per batch for them and SHALL NOT touch shared state per morsel for them. Counters feeding events SHALL be worker-local primitives.

#### Scenario: Morsel boundary hook allocates nothing without recording
- **WHEN** the worker's morsel-start and morsel-end bookkeeping runs repeatedly without an active recording, measured with `ThreadMXBean`
- **THEN** it allocates zero bytes per morsel

#### Scenario: Per-batch allocation unchanged without recording
- **WHEN** the same plan executes over 50 and over 450 batches on one worker without an active recording
- **THEN** the worker's allocated bytes per additional batch are zero, as before this change

#### Scenario: Recording enabled mid-session
- **WHEN** a recording starts while no query runs, and a query then executes
- **THEN** that query's events are all recorded

### Requirement: Single-query profile command
`./gradlew :benchmark:profileQuery -Pdb=<path> -Pquery=<text|@file> [-Pcodegen=<interpreted|eager|tiered>] [-Pwarmups=<n>]` SHALL open the database read-only, run the warmups unrecorded, run the query once under a JFR recording, and write the recording and a summary under `build/perf/<timestamp>/`. The command SHALL carry a finite timeout.

#### Scenario: Profile written
- **WHEN** `profileQuery` runs a supported query against a committed fixture database
- **THEN** the result directory holds the JFR recording, a JSON summary, and a text summary, and the database files are unchanged

#### Scenario: Missing argument
- **WHEN** `profileQuery` runs without `-Pdb` or without `-Pquery`
- **THEN** it fails before opening anything, naming the missing property

#### Scenario: Unsupported query
- **WHEN** `profileQuery` runs a query that fails with an unsupported-feature diagnostic
- **THEN** the command fails with that diagnostic and writes no summary

### Requirement: Profile summary content
The profile summary SHALL report: time per prepare phase; per pipeline its wall time, CPU time, and worker count; time, morsels, and output rows per operator type; bytes allocated during the recorded run; the top allocating types sampled by JFR; and the GC count and total pause time. It SHALL record the database path, query text, codegen mode, warmup count, and JDK.

#### Scenario: Summary agrees with the profile
- **WHEN** `profileQuery` runs a scan–extend–result query
- **THEN** the summary's output rows per operator type equal the execution profile's output rows for those operators, and every prepare phase appears with a nonnegative time

#### Scenario: GC and allocation reported
- **WHEN** a profiled run triggers no garbage collection
- **THEN** the summary reports a GC count of zero and a total pause of zero, and still reports allocated bytes
