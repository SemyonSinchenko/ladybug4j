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

### Requirement: Pinned LDBC dataset build
One command SHALL build an LDBC SNB Interactive v1 database at scale factor 0.1 by default, or 1 on request, from the LDBC Council `CsvBasic-StringDateFormatter` archive with the released `v0.22.1` `lbug_cli`. It SHALL verify the archive and binary SHA-256 against the committed dataset manifest before extracting or running anything, and SHALL carry a finite timeout.

#### Scenario: SF0.1 builds from pinned inputs
- **WHEN** the build command runs with the default scale on a machine with network access
- **THEN** it downloads the pinned SF0.1 archive and the pinned `lbug_cli` asset, verifies both SHA-256 values, and builds the database from the vendored workload schema, COPY statements, and secondary index statements

#### Scenario: Archive checksum mismatch
- **WHEN** the downloaded archive's SHA-256 differs from the manifest
- **THEN** the command fails naming the archive and both hashes, and no database file is created

#### Scenario: Scale without a pin
- **WHEN** the build command is asked for a scale whose archive has no SHA-256 in the manifest
- **THEN** it fails before any download, naming the scale and the missing pin

### Requirement: Dataset build output is checkpointed and local
The build SHALL end with `CHECKPOINT` and a clean exit of the native shell, and SHALL fail if any `.wal`, `.wal.checkpoint`, or `.shadow` file remains next to the database. It SHALL write the database and a local build record under the git-ignored build cache, never under a tracked path. The build record SHALL hold the database SHA-256 and size, the archive and binary identities, and the build time.

#### Scenario: Clean build
- **WHEN** an SF0.1 build completes
- **THEN** the database exists under the git-ignored build cache, no WAL or shadow file is next to it, and its build record holds the database SHA-256 and size, the archive SHA-256, and the `lbug_cli` asset SHA-256 and reported version

#### Scenario: Leftover WAL
- **WHEN** a WAL or shadow file is present next to the database after the native shell exits
- **THEN** the build fails naming the file, and no build record is written

#### Scenario: Nothing is tracked
- **WHEN** an SF0.1 build completes in a clean clone
- **THEN** `git status --porcelain` reports no new or changed file

### Requirement: Committed dataset manifest
A committed dataset manifest SHALL pin every dataset input: archive URLs with SHA-256 and size, the `lbug_cli` and `liblbug` assets, and the SHA-256 of each vendored schema, COPY, and query file used. For SF0.1 it SHALL record the native row count of every node and relationship table and the native result of every compatibility query. It SHALL NOT record database file bytes or hashes, which vary per build.

#### Scenario: Manifest pins the workload
- **WHEN** the manifest is read
- **THEN** each query file it lists carries a SHA-256 equal to that file's checksum in the workload provenance, and the schema and COPY files carry SHA-256 values equal to their vendored files

#### Scenario: Manifest records SF0.1 facts
- **WHEN** the manifest is read
- **THEN** it holds a native row count for each of the 8 node tables and 23 relationship tables, and a native result for each of the 30 LDBC regression queries

#### Scenario: Relationship counts read the CSR
- **WHEN** the manifest records a relationship table's row count
- **THEN** its query counts the source node's primary key over the extension, `MATCH (a:A)-[:R]->(b:B) RETURN COUNT(a.ID)`, not `COUNT(*)`, so the count is not rewritten to `COUNT_REL_TABLE`

### Requirement: Offline manifest check in the build gate
`./gradlew check` SHALL verify the dataset manifest offline: every pin is complete and well-formed, query, schema, and COPY checksums match the committed files, every capped query has its uncapped or full companion, and every excluded or known-failing query names its reason. The check SHALL NOT use the network, a native library or binary, or any dataset file.

#### Scenario: Query file changed
- **WHEN** a vendored query file's bytes differ from the checksum the manifest records for it
- **THEN** `./gradlew check` fails naming the query file

#### Scenario: No dataset present
- **WHEN** `./gradlew check` runs in a fresh clone with no build cache
- **THEN** the dataset manifest check passes and no test reads, builds, or downloads a dataset

### Requirement: Native results captured from exact query text
The native results in the dataset manifest SHALL be captured with the released `v0.22.1` `liblbug` from the exact bytes of each vendored query file, on a database built by the pinned build command, and rendered as the native value printer renders them. A query with `LIMIT` SHALL also have a companion captured without its `LIMIT`, recorded as a derived query with that edit stated.

#### Scenario: Capped distinct companion
- **WHEN** the manifest records q05, a distinct with `LIMIT 10` and no `ORDER BY`
- **THEN** it also records an uncapped q05 companion captured from the same text without `LIMIT 10`, and names that companion in q05's entry

#### Scenario: Ordered top-k companion
- **WHEN** the manifest records q11, q17, or q19, each an `ORDER BY … LIMIT 1`
- **THEN** each has a full companion captured without `LIMIT 1`, keeps native row order, and declares its order keys and directions

### Requirement: SF0.1 compatibility check command
`./gradlew :benchmark:ldbcCompatibility -Pdb=<path> [-Pthreads=<n,…>]` SHALL open the database read-only and run every table count and compatibility query of the manifest with 1 and 4 workers by default. It SHALL print one line per query and worker count with pass, fail, excluded, or known failure, exit nonzero on any failure, and carry a finite timeout. It SHALL NOT be part of `./gradlew check`.

#### Scenario: All supported queries match
- **WHEN** the command runs against a database built by the SF0.1 build command
- **THEN** every table count and every query not listed as a known failure matches its native result with 1 and 4 workers, every known failure reports as a known failure, the command exits zero, and the database files are byte-identical before and after

#### Scenario: Missing database argument
- **WHEN** the command runs without `-Pdb`
- **THEN** it fails before opening anything, naming the missing property

#### Scenario: A result differs
- **WHEN** one query's result differs from its native capture
- **THEN** the command reports that query and worker count with the first differing row or the differing row counts, still runs the remaining queries, and exits nonzero

### Requirement: Compatibility comparison rules
The check SHALL compare an unordered query as a multiset of rendered rows. A capped distinct SHALL match its captured row count, have pairwise-distinct rows, and have every row in its uncapped companion. An ordered query SHALL match under the `processor/order-by` tie contract, using its full companion for tied runs at a window edge.

#### Scenario: Limit through a tie
- **WHEN** q11's `LIMIT 1` cuts through a run of rows tied on its order key
- **THEN** the check accepts any row of that run that the full companion holds, and rejects a row outside it

#### Scenario: Any ten distinct rows
- **WHEN** Ladybug4j returns for q05 ten pairwise-distinct rows that all appear in the uncapped companion but differ from native's ten
- **THEN** the check reports q05 as passing

### Requirement: Excluded and known-failing queries
A query the engine cannot run yet SHALL be listed in the manifest as excluded with the diagnostic ID it fails with; the check SHALL pass it only if it fails at prepare with that diagnostic. A query that fails at SF0.1 scale for a reason assigned to a follow-up change SHALL be listed as a known failure with that change's number; the check SHALL fail if it unexpectedly passes.

#### Scenario: Excluded query still fails
- **WHEN** the check reaches an excluded query that fails at prepare with its listed diagnostic
- **THEN** the check reports it as excluded, not failed

#### Scenario: Known failure still fails
- **WHEN** a query listed as a known failure still differs from its native result or fails
- **THEN** the check reports it as a known failure naming its change, not failed

#### Scenario: Excluded query becomes runnable
- **WHEN** an excluded query no longer fails with its listed diagnostic
- **THEN** the check fails and tells the user to capture and record its native result

#### Scenario: Known failure is fixed
- **WHEN** a query listed as a known failure matches its native result
- **THEN** the check fails and tells the user to remove the known-failure entry

### Requirement: Pinned Hugging Face dataset downloads
An optional command SHALL fetch a Ladybug-published Hugging Face dataset only when the manifest pins its repository, revision commit, and the SHA-256 and size of each file. It SHALL verify every file before use. It SHALL rebuild from published Parquet with the pinned `lbug_cli` when the entry provides Parquet sources and their schema.

#### Scenario: Unpinned dataset
- **WHEN** the fetch command is asked for a dataset that the manifest does not pin
- **THEN** it fails before any network access, naming the dataset

#### Scenario: File hash mismatch
- **WHEN** a downloaded file's SHA-256 differs from its pin
- **THEN** the command fails naming the file and both hashes, and leaves no database

#### Scenario: Parquet rebuild
- **WHEN** a pinned entry provides Parquet sources and a schema
- **THEN** the command builds the database with the pinned `lbug_cli`, checkpoints it, and verifies it as the LDBC build does

### Requirement: Prebuilt database acceptance
A pinned prebuilt database file SHALL be accepted only if its header reports storage version 49 and no WAL or shadow file accompanies it. Otherwise the fetch command SHALL refuse and remove the downloaded file. Downloaded datasets SHALL be stored only under the git-ignored build cache and SHALL NOT be used by `./gradlew check`.

#### Scenario: Wrong storage version
- **WHEN** a pinned prebuilt database's header reports a storage version other than 49
- **THEN** the command refuses, naming the found and the required version, and removes the downloaded file

#### Scenario: Prebuilt with a WAL
- **WHEN** a pinned prebuilt dataset includes a `.wal` or `.shadow` file
- **THEN** the command refuses, naming that file
