# perf-harness Specification

## Purpose

Provides the bounded, reproducible measurement harness that later SIMD, codegen, and
operator decisions rest on: JMH microbenchmarks with fixed presets, JFR events that
attribute query time to prepare phases, pipelines, workers, and morsels, and a
single-query profile command.

## Requirements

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
Execution SHALL emit one JFR event per pipeline task, one per worker run of that task, and one per morsel a source claims. Morsel events SHALL carry the source's output rows, the rows reaching the sink, bytes decoded, pages pinned, and copied bytes per copy reason, all from worker-local counters. Per-operator counters SHALL be emitted once per morsel and operator. Worker events SHALL carry the time the worker's job waited between submission and start, and the time from the worker's start to its first morsel. Query events SHALL carry the calling thread's CPU time for the execution and the time that thread waited for results from the workers. These timings SHALL be taken only while the events are enabled.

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

#### Scenario: Worker and query timings bracket the execution
- **WHEN** a two-pipeline plan executes with several workers while a recording is active
- **THEN** every worker event has a non-negative queue wait and setup time, each worker's start minus its queue wait is not before its pipeline task's start, and the query event's result wait is at most its duration

#### Scenario: Timings cost nothing while disabled
- **WHEN** the steady-state and per-execution allocation-budget tests run without a recording
- **THEN** they pass unchanged, and no thread CPU time is read for the timing fields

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
A committed dataset manifest SHALL pin every dataset input: archive URLs with SHA-256 and size, the `lbug_cli` and `liblbug` assets, and the SHA-256 of each vendored schema, COPY, and query file used. For SF0.1 it SHALL record the native row count of every node and relationship table and the native result of every compatibility query. For SF1 and for every converted prebuilt database it SHALL record the native row count of every node and relationship table. It SHALL NOT record database file bytes or hashes, which vary per build.

#### Scenario: Manifest pins the workload
- **WHEN** the manifest is read
- **THEN** each query file it lists carries a SHA-256 equal to that file's checksum in the workload provenance, and the schema and COPY files carry SHA-256 values equal to their vendored files

#### Scenario: Manifest records SF0.1 facts
- **WHEN** the manifest is read
- **THEN** it holds a native row count for each of the 8 node tables and 23 relationship tables, and a native result for each of the 30 LDBC regression queries

#### Scenario: Manifest records SF1 and converted counts
- **WHEN** the manifest is read
- **THEN** the SF1 entry has an archive SHA-256 and size and a native row count for each of its node and relationship tables, and each converted prebuilt database has a native row count for each of its node and relationship tables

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
A pinned prebuilt database file SHALL be accepted only if its header reports storage version 49 and no WAL or shadow file accompanies it, or if the manifest pins a conversion for it. A pinned conversion SHALL name the source storage version, open a copy of the verified download once read-write with the pinned `v0.22.1` `lbug_cli`, run one read query, and close it cleanly. The converted file SHALL then report storage version 49, have no WAL or shadow file next to it, and match the native table counts the manifest records; otherwise the command SHALL refuse and remove it. Because two conversions of the same source are not byte-identical, a converted file SHALL be verified by version and counts, never by a file hash. Downloaded and converted datasets SHALL be stored only under the git-ignored build cache and SHALL NOT be used by `./gradlew check`.

#### Scenario: Wrong storage version
- **WHEN** a pinned prebuilt database's header reports a storage version other than 49 and the manifest pins no conversion for it
- **THEN** the command refuses, naming the found and the required version, and removes the downloaded file

#### Scenario: Prebuilt with a WAL
- **WHEN** a pinned prebuilt dataset includes a `.wal` or `.shadow` file
- **THEN** the command refuses, naming that file

#### Scenario: Pinned conversion
- **WHEN** a pinned prebuilt database reports the source storage version its conversion names
- **THEN** the command converts a copy with the pinned `lbug_cli`, the result reports storage version 49 with no WAL or shadow file, its native table counts match the manifest, and only the converted file remains in the build cache

#### Scenario: Conversion with a different source version
- **WHEN** a pinned prebuilt database reports a storage version other than the one its conversion names
- **THEN** the command refuses before running `lbug_cli`, naming both versions, and removes the download

#### Scenario: Converted counts differ
- **WHEN** a converted database's native count for a table differs from the manifest
- **THEN** the command refuses naming the table and both counts, and removes the converted file

### Requirement: Separate benchmark jar
The build SHALL produce, through its own task `fatJarWithBenchmark`, a jar `ladybug4j-<version>-bench.jar` holding everything the fat jar holds plus the benchmark runner classes, with the runner as `Main-Class` and the fat jar's `Add-Opens`, `Enable-Native-Access` and `Multi-Release` attributes. The fat jar `ladybug4j-<version>-all.jar` SHALL NOT contain benchmark classes, and building it SHALL NOT build the benchmark jar.

#### Scenario: Fat jar stays free of the runner
- **WHEN** the fat jar is built
- **THEN** it contains no class of the benchmark subproject, its `Main-Class` is still the launcher, and the benchmark jar was not built

#### Scenario: Benchmark jar starts the runner
- **WHEN** the benchmark jar is started as `java --add-modules jdk.incubator.vector -jar ladybug4j-<version>-bench.jar --help` on the pinned JDK
- **THEN** it prints the runner's help and exits zero

#### Scenario: Benchmark jar build is reproducible
- **WHEN** the benchmark jar is built twice from the same tree
- **THEN** the two jars are byte-identical

### Requirement: Benchmark runner command
The runner SHALL take a database path, a query file, warm-up and measurement settings, execution modes, a worker count, a memory budget, an optional CPU list and an output path. A root `make` target SHALL build the benchmark jar and run the runner with a finite timeout. Invalid arguments SHALL fail before any JVM is forked or any database is opened. The runner SHALL NOT run as part of `./gradlew check`.

#### Scenario: Missing database
- **WHEN** the runner starts without a database path, or with a path that does not exist
- **THEN** it exits with code 2 naming the missing or absent database, and no JVM is forked

#### Scenario: Unknown mode
- **WHEN** the runner is asked for mode `verify` or `fast`
- **THEN** it exits with code 2 listing the accepted modes `interpreted`, `eager` and `tiered`, and no JVM is forked

#### Scenario: Not part of the build gate
- **WHEN** `./gradlew check` runs in a fresh clone
- **THEN** no benchmark runner fork starts and no benchmark result document is written

### Requirement: Query file
A query file SHALL list named queries; each entry has a unique name, its Cypher text either inline or as a path relative to the query file, and optional parameter values: a JSON integer is an `INT64`, a string a `STRING`, a Boolean a `BOOL`, `null` an untyped null, and an object `{"date": "YYYY-MM-DD"}` a `DATE`. A malformed file, a duplicate or empty name, an entry with both or neither text form, or an unreadable query path SHALL fail before any JVM is forked, naming the entry.

#### Scenario: Inline and file queries
- **WHEN** a query file lists one entry with inline Cypher and one with a path to a `.cypher` file next to it
- **THEN** both queries run, and the result names them with their entry names in file order

#### Scenario: Duplicate name
- **WHEN** two entries of a query file have the same name
- **THEN** the runner exits with code 2 naming the duplicate, and no JVM is forked

#### Scenario: Missing query path
- **WHEN** an entry's query path does not exist
- **THEN** the runner exits with code 2 naming the entry and the path, and no JVM is forked

#### Scenario: Typed parameter values
- **WHEN** an entry carries `{"id": 42, "name": "Ann", "flag": true, "none": null, "since": {"date": "2011-01-01"}}`
- **THEN** the query runs with `id` as `INT64`, `name` as `STRING`, `flag` as `BOOL`, `none` as an untyped null and `since` as `DATE`

### Requirement: One fresh JVM per query, mode and fork
Without a client count, each combination of query, execution mode and fork index SHALL run in its own freshly started JVM, which opens the database once and prepares the query once. The runner SHALL run these JVMs one at a time. For each query it SHALL run every requested mode before the next query starts, rotating the mode order by one position from one query to the next. With a client count, the runner SHALL follow "Load mode" instead.

#### Scenario: Modes interleaved per query
- **WHEN** a query file with queries `a` and `b` runs with modes `interpreted`, `eager` and `tiered` and one fork
- **THEN** six JVMs run one after another, in the order `a/interpreted`, `a/eager`, `a/tiered`, `b/eager`, `b/tiered`, `b/interpreted`

#### Scenario: Forks never overlap
- **WHEN** a run with several queries, modes and forks executes
- **THEN** no two runner JVMs are alive at the same time

### Requirement: Cold measurement
Each fork SHALL time, before anything else runs in it, the database open, the preparation of its query, and the first execution until its result is fully drained, and report them separately and as their sum. A fork's cold timings SHALL be recorded even when its warm-up never becomes stable.

#### Scenario: Cold timings reported
- **WHEN** one supported query runs with two forks
- **THEN** its result holds two cold entries, each with nonnegative open, prepare and first-execution times and a total equal to their sum

### Requirement: Warm-up until stable
After the cold execution, a fork SHALL warm up by repeating the prepared execution for at least the minimum warm-up time, then until the last window of runs has a relative spread `(max − min) / median` at most the configured bound and the JIT compiled for at most 30 ms during the last three seconds or more of warm-up, or the maximum warm-up time is reached. The native runner, which has no JIT, and a JVM that does not expose its compilation time SHALL warm up on the spread alone. The result SHALL record the warm-up runs, time, whether it ended stable, and, when it did not, whether the spread, the compilation or both failed.

#### Scenario: Stable warm-up
- **WHEN** a query's last window of warm-up runs has a relative spread within the bound after the minimum time and the JIT compiled for at most 30 ms during the last three seconds
- **THEN** warm-up ends, and the result records the warm-up as stable with its run count and time

#### Scenario: Compilation still running
- **WHEN** a query's last window is within the spread bound but the JIT compiled for more than 30 ms since the quiet span began less than three seconds ago
- **THEN** warm-up continues

#### Scenario: Warm-up never stabilizes
- **WHEN** a query's spread stays above the bound, or compilation keeps running, until the maximum warm-up time
- **THEN** warm-up ends at the maximum, measurement still runs, and the result records the warm-up as not stable with the condition that failed

#### Scenario: Overlapping compilations
- **WHEN** compilations of about half a second each overlap on one CPU, so that a whole second passes without one completing, while more are queued
- **THEN** warm-up continues until three seconds pass with at most 30 ms of completed compilation

### Requirement: Measured executions and statistics
After warm-up, a fork SHALL run measured executions until it has both the configured number of runs and the configured minimum measurement time, stopping early only when the maximum measurement time is reached after at least one execution. Each measured time SHALL span from the start of execution until the result is fully drained and released. The result SHALL report run count, median, p95, mean and minimum over the measured runs of all forks.

#### Scenario: Statistics over measured runs
- **WHEN** a query is measured with 10 runs in each of 2 forks
- **THEN** its result reports 20 runs, and its median, p95, mean and minimum are computed over exactly those 20 times

#### Scenario: Minimum measurement time
- **WHEN** a query whose execution takes about 3 ms is measured with 30 runs and a minimum measurement time of 5 s
- **THEN** the fork measures until 5 s have passed, and reports all executions of that time

#### Scenario: Prepare is not measured warm
- **WHEN** measured executions run
- **THEN** no measured execution parses, binds, plans or lowers the query again

### Requirement: Full drain through the Arrow stream
Every execution, cold, warm-up and measured, SHALL export its result through the Arrow C Data stream, import it in the same JVM, read every batch to the end, and release every batch and the stream. Draining SHALL create no Java object per row or value.

#### Scenario: Result fully read
- **WHEN** a query returning several batches is executed by the runner
- **THEN** every batch is imported and released, the reported row count equals the query's row count, and no export stays live after the execution

#### Scenario: Drain allocation
- **WHEN** a drain over 50 and over 450 batches of `INT64` and `STRING` columns is measured with `ThreadMXBean`
- **THEN** the allocated bytes per additional batch stay within a small constant that does not depend on the batch's row count

### Requirement: Result checksums
Each execution SHALL compute an order-sensitive checksum and an order-insensitive checksum of its result from the logical values of every column and row, independent of batch boundaries, slicing and offset width. Committed test vectors SHALL pin both checksums for every exportable logical type, nulls included, so another engine's runner can reproduce them. They SHALL also pin `TIMESTAMP`, `DECIMAL` and `INTERVAL`, which native results carry before Ladybug4j exports them; a type becomes covered by the Java checksum when it becomes exportable.

#### Scenario: Test vectors
- **WHEN** the checksum is computed over each committed test vector whose types are all exportable
- **THEN** both checksums equal the committed values

#### Scenario: Batch boundaries do not matter
- **WHEN** the same rows are split into batches in two different ways
- **THEN** both checksums are equal for the two splits

#### Scenario: Row order
- **WHEN** two results hold the same rows in different orders
- **THEN** their order-insensitive checksums are equal and their order-sensitive checksums differ

#### Scenario: Temporal and decimal vectors
- **WHEN** the committed test vectors are read
- **THEN** they hold vectors for `TIMESTAMP`, `DECIMAL` with at least two scales, and `INTERVAL`, each with a null, and a vector of an exportable type is never skipped

### Requirement: Correctness gates timing
Every execution of a query in a fork SHALL produce the same row count and order-insensitive checksum as the fork's cold execution; otherwise the query SHALL be reported as `mismatch` for that mode with no timing statistics. When several modes run, the result SHALL state for each query whether row count and order-insensitive checksum agree across all modes.

#### Scenario: A run differs
- **WHEN** one measured execution of a query returns a different row count than its cold execution
- **THEN** the query is reported as `mismatch` for that mode, no median or other statistic is reported for it, and the runner exits with code 1

#### Scenario: Modes disagree
- **WHEN** a query returns different order-insensitive checksums under `interpreted` and `eager`
- **THEN** the result marks the query as inconsistent across modes, and the runner exits with code 1

### Requirement: Unsupported and failing queries
A query whose preparation or execution fails with an unsupported-feature diagnostic SHALL be reported as `unsupported` with that diagnostic ID and no timing. A parameter value of a type the query file cannot map SHALL be reported as `unsupported` with the parameter-type diagnostic, without forking. Any other failure SHALL be reported as `failed` with its message. Neither SHALL stop the remaining queries.

#### Scenario: Unsupported query
- **WHEN** a query file holds a query that fails with an unsupported-feature diagnostic, such as an `UNWIND` query failing with `LBJ-parser-unsupported-clauses`, followed by a supported query
- **THEN** the first is reported as `unsupported` with that diagnostic and no timing, the second is measured, and the runner exits with code 0

#### Scenario: Parameterized query
- **WHEN** a query entry carries parameter values of supported types
- **THEN** every cold and measured execution runs the prepared statement with those values, and the query is measured like any other

#### Scenario: Unmappable parameter value
- **WHEN** a query entry carries a fractional number, an array, or an object other than the date form as a parameter value
- **THEN** it is reported as `unsupported` with the parameter-type diagnostic naming the parameter, and no JVM is forked for it

#### Scenario: Failing query
- **WHEN** a query fails with an error that is not an unsupported-feature diagnostic
- **THEN** it is reported as `failed` with the error's message, the remaining queries still run, and the runner exits with code 1

### Requirement: Fork timeout
Every fork SHALL carry a finite timeout. A fork that exceeds it SHALL be stopped, its query reported as `timeout` for that mode with the cold timings it completed, and the remaining forks SHALL still run.

#### Scenario: Slow query
- **WHEN** a fork's query does not finish before the fork timeout
- **THEN** the fork's JVM is stopped, the query is reported as `timeout` for that mode, the next fork starts, and the runner exits with code 1

### Requirement: CPU pinning and machine facts
With a CPU list, the runner SHALL start every fork restricted to exactly those CPUs, and SHALL fail before forking when it cannot apply the restriction. The result SHALL record the CPU list, the CPU model, the logical CPU count, and, when the operating system exposes them, the current frequency and governor of each CPU the forks may use.

#### Scenario: Pinned run
- **WHEN** the runner runs with CPU list `0-3` on Linux
- **THEN** every fork sees exactly 4 available processors, and the result records the list `0-3` and the CPU model

#### Scenario: Pinning unavailable
- **WHEN** a CPU list is given and the runner cannot restrict a process to CPUs on this machine
- **THEN** it exits with code 2 explaining that pinning is unavailable, and no JVM is forked

#### Scenario: No frequency information
- **WHEN** the operating system exposes no CPU frequency or governor
- **THEN** the result records those facts as absent, and the run proceeds

### Requirement: Benchmark result document
The runner SHALL write one JSON document with a schema identifier, `engine` set to `ladybug4j`, the engine version, the runner settings, the JVM version, vendor and flags of the forks, the engine options, the operating system, the machine facts, and the database path, header storage version, size and SHA-256. Per query and mode it SHALL hold the status and, when measured, the statistics, cold timings, warm-up facts, rows and both checksums. The same schema SHALL also carry native Ladybug results: `engine` set to `native`, mode `native`, and null for every JVM and code generation fact.

#### Scenario: Complete document
- **WHEN** a run of one supported query in one mode completes
- **THEN** the document holds every field above, its storage version is 49, and its database SHA-256 equals the database file's checksum

#### Scenario: Document written whole
- **WHEN** a run is stopped between two forks
- **THEN** the output path holds either no document or a complete earlier one, never a partial document

#### Scenario: Database unchanged
- **WHEN** a run over a committed fixture database completes
- **THEN** the database files are byte-identical before and after

#### Scenario: Native document accepted
- **WHEN** the document tests read a committed sample document with `engine` set to `native`
- **THEN** it has exactly the documented top-level and per-query fields, its mode is `native`, and its JVM, code generation and C2 facts are null

### Requirement: Code generation facts per query and mode
Per query and mode, the result SHALL record the regions that ran generated, the regions that fell back with their reasons, the total compile time, the cache hits, misses and timeouts, and the C2 compilations of generated classes, split into cold, warm-up and measured phases, with the time from the fork's start to the first one.

#### Scenario: Eager mode compiles
- **WHEN** a query with an eligible region runs in mode `eager`
- **THEN** its result records that region as generated with a nonzero compile time and one cache miss in the cold phase

#### Scenario: Interpreted mode compiles nothing
- **WHEN** a query runs in mode `interpreted`
- **THEN** its result records no generated region, zero compile time, no cache event, and no C2 compilation of a generated class

#### Scenario: Generated stages are hidden classes
- **WHEN** C2 compiles a generated stage class, whose name in the compilation event carries the hidden-class suffix `/0x...`
- **THEN** the C2 count of generated classes for that phase includes the compilation

### Requirement: Runner help describes its formats
The runner's `--help` SHALL describe the options with their defaults, the query file format with an example, and the fields of the result document. Tests SHALL pin that every documented option is accepted and that a result document has exactly the documented top-level fields.

#### Scenario: Help and parser agree
- **WHEN** the help text is compared with the options the runner accepts
- **THEN** every option the runner accepts appears in the help, and every option the help names is accepted

#### Scenario: Help and document agree
- **WHEN** a result document is written
- **THEN** its top-level fields and per-query fields are exactly the ones the help names

### Requirement: Scripted remote measurement session
Performance numbers that a gate or decision record relies on SHALL come from a session on one dedicated instance, driven by committed session scripts. The session SHALL run its phases one at a time in a fixed order, each phase and each step under a finite timeout, and SHALL write every output and log into one results directory before the next phase starts. Raw result files SHALL NOT be committed.

#### Scenario: Restart after a dropped connection
- **WHEN** the session script is started again after an interruption
- **THEN** it skips every phase that finished and continues with the first unfinished one

#### Scenario: Restart inside a phase
- **WHEN** the session script is started again while a phase had finished some of its steps
- **THEN** it skips the finished steps of that phase and runs only the remaining ones

#### Scenario: Phase overrun
- **WHEN** a phase reaches its bound
- **THEN** the running step is stopped, the phase is recorded as overrun, and the session continues with the next phase

### Requirement: Instance facts and CPU placement
A session SHALL record the instance facts (instance type, CPU model and flags, microcode, core map, kernel, memory) and the steal time before and after each phase. It SHALL derive the CPU placement from the core map: the operating system and the controller processes on core 0, every measured process pinned to CPUs whose SMT siblings stay idle.

#### Scenario: Instance facts recorded
- **WHEN** a session completes
- **THEN** its results hold the instance type, the CPU model and flags, the core map, the CPU placement used for each phase, and the steal time before and after each phase

#### Scenario: Measured processes stay on their CPUs
- **WHEN** a single-threaded benchmark runs in the session
- **THEN** its process runs on the one logical CPU the placement names, and the controller that launched it runs on core 0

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

### Requirement: Noise rule for recorded numbers
A recorded performance number SHALL carry its run-to-run spread and its session's stability verdict. A session SHALL be stable when every calibration median is within 3 % of the first and each calibration's spread is at most 5 %; this is the noise rule that session calibration applies. Each gate SHALL state its own acceptance rule in its change's design, such as the per-fork medians it compares and the threshold a ratio must meet. A number that falls outside its gate's acceptance rule, or that a session which is not stable recorded, SHALL be labelled noisy. A number that no gate covers SHALL be labelled noisy when its own spread exceeds 5 %. No decision SHALL rest on a noisy number.

#### Scenario: Noisy number
- **WHEN** a query's `(p95 - median) / median` is 8 % in a stable session and no gate covers the number
- **THEN** the report lists the number with its spread and the label noisy, and no decision rests on it

#### Scenario: Drifting session
- **WHEN** the last calibration's median is 6 % above the first's
- **THEN** every number of the session is labelled noisy

#### Scenario: Gate states its own rule
- **WHEN** a gate's design accepts a ratio from per-fork medians when every fork stays within the gate's stated threshold, and one fork exceeds it
- **THEN** the report lists the gate's numbers with their spread and the session's stability verdict, and labels that ratio noisy

### Requirement: LSQB query set
A vendored LSQB query set SHALL hold the LSQB pattern-counting queries adapted to the schema of the pinned LSQB database, each with its upstream source, license, and the adaptation made, and the manifest SHALL pin each query file's SHA-256.

#### Scenario: Unsupported in Ladybug4j
- **WHEN** an LSQB query needs a feature Ladybug4j does not implement yet
- **THEN** the benchmark runner reports it as `unsupported` with its stable diagnostic, and the query stays in the set

### Requirement: LSQB native results
For each LSQB query the manifest SHALL record the native result captured with the released `liblbug` with 1 and 4 native threads, or the native error when native Ladybug rejects the query. An offline check SHALL fail when a vendored query has no capture or when the two thread counts disagree.

#### Scenario: Captured query
- **WHEN** an LSQB query runs natively with 1 and 4 threads on the converted database
- **THEN** both runs return the same count, and the manifest records it for the query

#### Scenario: Query without capture
- **WHEN** an LSQB query file is added without a native capture
- **THEN** the offline check fails naming the query

### Requirement: Load mode
With a client count `n`, the runner SHALL run, per execution mode, one fresh JVM that opens the database once and runs `n` client threads. Each client SHALL use its own connection, prepare every query once, and execute them in a per-client order derived from a fixed seed, draining every result. The runner SHALL measure for a fixed time after a warm-up time, then stop the clients within the join timeout. A client count that is not a positive integer SHALL fail with code 2 before any JVM starts.

#### Scenario: Several clients
- **WHEN** a query file with two queries runs in load mode with 4 clients, 2 s of warm-up and 5 s of measurement
- **THEN** one JVM per mode runs, four connections execute concurrently, and the result holds every query's count of measured executions and its latency statistics

#### Scenario: Normal options apply
- **WHEN** a load run is started with a worker count, a memory budget, a CPU list, and a JVM option
- **THEN** the load JVM opens the database with that worker count and memory budget, runs on those CPUs, and has that JVM option

#### Scenario: Invalid client count
- **WHEN** the runner is asked for 0 clients
- **THEN** it exits with code 2 naming the client count, and no JVM starts

### Requirement: Load mode verifies every result
In load mode, every execution's row count and order-insensitive checksum SHALL equal that query's first execution in the same JVM; otherwise the run SHALL be reported as `mismatch` with no statistics.

#### Scenario: Unstable result under load
- **WHEN** one execution in load mode returns a different row count than the query's first execution
- **THEN** the run is reported as `mismatch` with no statistics, and the runner exits with code 1

### Requirement: Load result document
A load mode run SHALL write one JSON document with its own schema identifier, the run-level fields of the benchmark result document, and the client count, seed, warm-up and measurement times. Per mode it SHALL hold the measured executions, the executions per second, and the process CPU time. Per query and mode it SHALL hold the status, measured executions, executions per second, and latency median, p95, p99, and maximum. The native runner SHALL write the same document with `engine` `native`.

#### Scenario: Complete load document
- **WHEN** a load run of one mode completes
- **THEN** the document holds every field above, and the sum of the per-query measured executions equals the mode's total

#### Scenario: Help names the load document
- **WHEN** a load document is written
- **THEN** its top-level and per-query fields are exactly the ones the help names for load mode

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

### Requirement: Typed experiment queries
The typed experiment's query files SHALL be generated from committed templates, one per scale, covering per included column the shapes scan, filter at 1 %, 10 % and 50 %, deep predicate, aggregate, group by, top-k, distinct, extend with an edge filter, and nested access, wherever native `v0.22.1` binds the shape for the type. Filter thresholds SHALL come from the generator. The manifest SHALL pin each file's SHA-256, checked offline.

#### Scenario: Known selectivity
- **WHEN** the `filter-10` query of the long string column runs on any scale
- **THEN** its count equals 10 % of the node count exactly, because that column starts with the zero-padded row ID; the numeric and temporal filters select their fraction of a uniform range

#### Scenario: Edited query file
- **WHEN** a generated query file is edited by hand
- **THEN** the offline check fails naming the file and telling the user to run the query generation target

### Requirement: Per-query memory limit option
The benchmark runner SHALL accept a per-query memory limit, in measurement mode and load mode, and every worker SHALL open the database with it. The effective limit SHALL be the smaller of this limit and the memory budget. The result document SHALL record both. An invalid size SHALL fail with code 2 before any JVM starts.

#### Scenario: Explicit limit below the budget
- **WHEN** a query runs with a 24 GiB budget and a 20 GiB per-query limit
- **THEN** the worker's effective per-query limit is 20 GiB, and the document records both values

#### Scenario: Limit above the budget
- **WHEN** a query runs with a 4 GiB budget and an 8 GiB per-query limit
- **THEN** the effective per-query limit is 4 GiB

#### Scenario: Invalid limit
- **WHEN** the runner is started with `--query-memory-limit 0`
- **THEN** it exits with code 2 naming the option, and no JVM starts

### Requirement: Typed data without native divergences
The typed experiment generator SHALL NOT write a negative zero, and its group-by queries over floating-point columns SHALL use only order-independent aggregates, so every typed query has one correct result at every worker count.

#### Scenario: No negative zero
- **WHEN** the generator writes scale `small`
- **THEN** no FLOAT or DOUBLE field is a negative zero

#### Scenario: Group over a floating column
- **WHEN** the group-by query of a DOUBLE column runs at 4 workers in two executions
- **THEN** both executions return the same rows and checksum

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
The Java runner SHALL record per fork the voluntary and involuntary context switches summed over every thread of the process, minor and major page faults, peak thread count, and safepoint count and time. A fact the platform does not provide SHALL be recorded as absent, never as zero. A thread that ends while the runner reads the counters SHALL be skipped, and the record SHALL state how many threads were read.

#### Scenario: Platform without a source
- **WHEN** the runner runs where `/proc/self/status` does not exist
- **THEN** the context-switch and page-fault facts are absent and the run continues

#### Scenario: Worker threads counted
- **WHEN** a fork runs a query with four engine workers
- **THEN** its context switches include those of the worker threads, not only the main thread

### Requirement: Measurement-only engine options
The Java runner SHALL accept `--engine-option <name>=<value>` for an allowlist of existing internal settings: `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`, `join.directEnabled`, `aggregate.directorySlots`, `codegen.tieredThreshold`, `codegen.adaptiveBatchThreshold`, `scheduler.rowsPerWorker`, and `database.exclusiveReads`. It SHALL reject any other name or an invalid value before running a query, record every option set in the result document, and describe the option as for measurements only.

#### Scenario: Unknown option
- **WHEN** the runner is started with `--engine-option buffer.pool=1g`
- **THEN** it exits with an error naming the allowed options and runs no query

#### Scenario: Recorded option
- **WHEN** the runner runs with `--engine-option region.chunkBytes=1048576`
- **THEN** every process uses that chunk size and the result document's settings list the option

#### Scenario: Minimum morsels per worker
- **WHEN** the runner runs with `--engine-option scheduler.rowsPerWorker=65536`
- **THEN** every pipeline whose source reports its work runs one worker per 65,536 rows, rounded up, up to the thread count, and a value outside 1 to 16,777,216 is rejected before any query

#### Scenario: Exclusive reads
- **WHEN** the runner runs with `--engine-option database.exclusiveReads=true`
- **THEN** every process opens its database with exclusive reads, and the result document's settings list the option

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

### Requirement: JIT facts per fork
The Java runner SHALL record per fork, from the fork's flight recording, the deoptimizations by method and reason, the compilation count of the most compiled methods, the compilation failures, and the methods compiled at the top tier more than 10 times as a recompilation storm. The native runner SHALL record these facts as null, and the checkpoint report SHALL list every storm by cell.

#### Scenario: Storm flagged
- **WHEN** a kernel method is recompiled at the top tier more than 10 times in one fork
- **THEN** the result document names it under the fork's recompilation storm and the report lists the cell

### Requirement: Cross-session checkpoint comparison
The checkpoint report SHALL accept a previous session's fetched results and SHALL list, for every gap, ratio and family table both sessions share, the new value, the previous value and their ratio, with native's change between the sessions beside each Ladybug4j ratio. A compared cell SHALL be labelled noisy when either session failed its stability verdict or when the sessions' shared cells differ by more than the noise rule.

#### Scenario: Comparison with the previous round
- **WHEN** the report runs with the previous round's results
- **THEN** every shared cell lists both values and their ratio, and native's ratio between the sessions is shown beside it

#### Scenario: Unstable previous session
- **WHEN** the previous session failed its stability verdict
- **THEN** every compared cell is labelled noisy

### Requirement: Fork spread in the checkpoint report
For every cell with two or more forks, the checkpoint report SHALL list per query the ratio of the slowest to the fastest fork median, SHALL flag queries above 1.3, and SHALL show the fork's recompilation storms next to them.

#### Scenario: Bimodal query
- **WHEN** one fork of a query measures 8 ms and the other 150 ms
- **THEN** the report flags the query with a spread of about 19 and lists any storm of either fork

### Requirement: Cut steps leave no process behind
A session step that the kit cuts at its bound, times out or stops SHALL end its whole process tree before the next step starts, and the kit SHALL record a step whose processes did not end as failed.

#### Scenario: Runner cut mid-cell
- **WHEN** a phase bound cuts a runner cell while a fork JVM runs
- **THEN** the fork JVM ends before the next step starts, and the next calibration runs on an idle machine

### Requirement: Comparable windows in a comparison
The two sides of every ratio a checkpoint report computes SHALL use the same warm-up and measuring windows, and the report SHALL flag any pair that does not.

#### Scenario: Adaptive against interpreted
- **WHEN** the report compares an adaptive-mode cell with its interpreted baseline
- **THEN** both cells used the same windows, or the ratio is flagged

### Requirement: Profiles build only the datasets they read
A session profile's dataset phase SHALL build exactly the datasets its phases read, and the kit's offline check SHALL fail for a profile phase that does not name the datasets it reads.

#### Scenario: Profile without temporal cells
- **WHEN** a profile none of whose phases reads temporal `medium` or `large` runs its dataset phase
- **THEN** neither dataset is built

### Requirement: Cells start only when they can end within their phase
Before a runner cell starts, the kit SHALL compute the cell's longest possible time from its query count, modes, forks and windows, and SHALL skip the cell, recording why, when that time exceeds what is left of the phase; the phase SHALL continue with its next cell.

#### Scenario: Long cell late in a phase
- **WHEN** a typed cell whose longest time is 50 minutes would start with 10 minutes left in its phase
- **THEN** the cell does not start, its skip is recorded with both times, and the phase's next cell is considered

### Requirement: Per-fork medians in the result
The runner result SHALL state, per query and mode, the warm median of every fork beside the pooled statistics, so a query whose forks disagree is visible.

#### Scenario: Bimodal query
- **WHEN** a query runs in several forks whose warm medians differ
- **THEN** the result lists each fork's warm median and the pooled statistics unchanged

### Requirement: Checkpoint ratios against native from one session
Every Ladybug4j / native ratio a checkpoint report states SHALL divide a Ladybug4j cell by the native cell of the same query, dataset, worker count and session, run interleaved on the same host. A ratio computed against another session's cells SHALL be labelled context.

#### Scenario: Host drift between sessions
- **WHEN** native's times differ by more than the noise rule between this session and the previous one
- **THEN** every ratio in the report's thesis tables still comes from this session's native and Ladybug4j cells

#### Scenario: Native cell missing
- **WHEN** a query's native cell failed or was dropped in the session
- **THEN** the report lists no ratio for that query in its thesis tables and names the query as unpaired

### Requirement: Diagnostic index of a checkpoint session
A checkpoint session SHALL write a diagnostic index listing every profiled fork's recording, profile and log by query, engine, mode, worker count and kind, and SHALL record why a planned kind is absent. Profiled forks SHALL NOT be timing cells.

#### Scenario: Profiler unavailable
- **WHEN** `perf` or `hsdis` is missing or the instance exposes no hardware counters
- **THEN** the index records the kind as absent with the reason, and the session continues

#### Scenario: Recorded fork excluded from timing
- **WHEN** a fork runs with a profiler agent or a compilation log
- **THEN** its timings appear in no timing table of the report

### Requirement: Measured window per fork
The Java runner SHALL record per fork the wall-clock start and end of its measured executions, in milliseconds since the epoch, taken outside every timed execution; the native runner SHALL record it as null.

#### Scenario: Window recorded
- **WHEN** a query runs in one mode with one fork
- **THEN** its result holds one measured window whose end is not before its start

### Requirement: Instructions per bound node and per edge
For a cell of the fan-out ladder or of the typed `extend` shape, the kit SHALL record the retired instructions of the measured executions per bound node and per traversed edge, for Ladybug4j and native on the same host, when the host exposes the instruction counter; otherwise it SHALL record the fact as absent with the reason.

#### Scenario: Counter available
- **WHEN** an extend cell runs on a host whose `perf` exposes `instructions`
- **THEN** its result lists instructions per bound node and per edge for both engines

#### Scenario: Counter absent
- **WHEN** the host does not expose the instruction counter
- **THEN** the cell records the fact as absent with the reason and its timings remain valid

### Requirement: Instructions per input row of grouping
For a cell of the typed `group`, `agg`, `topk` or `distinct` shape, each of which reads every typed node, the kit SHALL record the retired instructions of the measured executions per input row, for Ladybug4j and native on the same host, when the host exposes the instruction counter; otherwise it SHALL record the fact as absent with the reason.

#### Scenario: Counter available
- **WHEN** a `group`, `agg`, `topk` or `distinct` cell runs on a host whose `perf` exposes `instructions`
- **THEN** its result lists instructions per input row for both engines

### Requirement: JIT compilation facts per fork
The Java runner SHALL record per fork the JIT compilation time accrued during warm-up and during the measured window, and the number of C2 compilations in the measured window when the JVM exposes it; a fact the JVM does not expose SHALL be recorded as absent, never as zero.

#### Scenario: Compilation in the measured window
- **WHEN** a method is compiled while measured executions run
- **THEN** that fork's measured-window compilation time is above zero

### Requirement: Slow-streak facts per fork
The runner SHALL record per fork the share of measured executions slower than 1.5 times that fork's median and the longest run of consecutive such executions.

#### Scenario: Intermittent slow executions
- **WHEN** a fork's measured executions alternate between a fast time and a time three times as long, in streaks
- **THEN** the fork's slow share is above zero and its longest slow streak is the longest such streak

### Requirement: Fork outcomes per result file
The Java and native runners SHALL keep each fork's spec, outcome and log in a directory named after the result file (`workers/<result file name without .json>/` beside the result), so that cells writing their results into the same directory never overwrite each other's fork outcomes.

#### Scenario: Two cells side by side
- **WHEN** a one-worker cell writes `native-t1.json` and then a seven-worker cell writes `native-t7.json` into the same directory
- **THEN** the one-worker cell's fork outcomes stay in `workers/native-t1/`, unchanged by the seven-worker cell

### Requirement: Cut cells keep finished queries
When a benchmark cell is cut at its step limit, the kit SHALL write a result document holding the queries whose forks finished, marked as a partial cell, so that a long cell does not lose the queries it completed.

#### Scenario: Cell cut after some queries
- **WHEN** a cell over 20 queries is cut after 11 finished
- **THEN** its result lists the 11 queries with their timings and marks the cell partial

### Requirement: Checkpoint timing cells use the steady-state windows
Every timing cell of a checkpoint or re-baseline session, native and Ladybug4j alike, SHALL run with at least 20 s of minimum warm-up, the compile-quiescent warm-up rule, at least 30 measured runs and at least 5 s of measurement. The checkpoint report SHALL flag every ratio that uses a cell measured with shorter windows, and SHALL label a cross-session comparison with a session whose windows differ as context.

#### Scenario: Typed cell
- **WHEN** a re-baseline session runs a typed `medium` cell
- **THEN** both the native and the Ladybug4j cell warm up for at least 20 s until compile-quiescent and measure at least 30 runs and 5 s

#### Scenario: Earlier session with short windows
- **WHEN** the report compares a ratio with a previous session whose typed cells warmed up for 2-5 s
- **THEN** the previous value is shown labelled context, and the comparison is not counted as a change
