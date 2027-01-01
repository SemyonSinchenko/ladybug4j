# benchmark/perf-harness Specification

## Purpose
Defines the bounded, reproducible measurement harness: the JMH command with presets, the single-query profile command, the engine-neutral benchmark runner protocol that the Java runner and the native Ladybug runner both follow, the result documents, the dataset manifest with its offline check, the compatibility check, and the benchmark matrix kit that runs both engines side by side from committed plans, with its report and warm attribution profiles.

## Requirements

### Requirement: Separate benchmark jar
The build SHALL produce, through its own task `fatJarWithBenchmark`, a jar `ladybug4j-<version>-bench.jar` holding everything the fat jar holds plus the benchmark runner classes and the Arrow Java consumer the runner reads results with (Arrow Java, Jackson and SLF4J, with their license and notice files under `META-INF/consumer-licenses/`), with the runner as `Main-Class`, the fat jar's `Enable-Native-Access` and `Multi-Release` attributes, and `Add-Opens: java.base/java.nio`, which the Arrow Java consumer needs and the engine does not. The fat jar `ladybug4j-<version>-all.jar` SHALL NOT contain benchmark classes or Arrow Java, and building it SHALL NOT build the benchmark jar.

#### Scenario: Fat jar stays free of the runner
- **WHEN** the fat jar is built
- **THEN** it contains no class of the benchmark subproject and no Arrow Java class, its `Main-Class` is still the launcher, and the benchmark jar was not built

#### Scenario: Benchmark jar starts the runner reproducibly
- **WHEN** the benchmark jar is built twice from the same tree and started as `java --add-modules jdk.incubator.vector -jar ladybug4j-<version>-bench.jar --help` on the pinned JDK
- **THEN** the two jars are byte-identical, and the jar prints the runner's help and exits zero

### Requirement: Committed harness configuration
Every session-tunable constant of the measurement kit (runner defaults, warm-up and series sizes, JIT and load thresholds, JMH presets, the noise rule, idle states, checkpoint windows) SHALL have exactly one definition, in the committed file `benchmark/harness/harness-config.json`. The Java runner, the build-logic JMH presets and the Python kit SHALL read it and keep no literal copy; the benchmark jar and the build-logic plugin SHALL carry the same file.

#### Scenario: Every reader takes its values from the file
- **WHEN** the harness self-tests run in `check`
- **THEN** every key has its declared kind, every key a reader needs is present, the copies on the benchmark jar and plugin classpaths equal the committed file, and no reader source holds a literal copy of a configured value

#### Scenario: Missing key
- **WHEN** a reader loads a configuration that lacks a key it needs or holds it with the wrong kind
- **THEN** loading fails naming the key

### Requirement: JMH command with presets
One root command, `./gradlew jmh -Ppreset=<smoke|full|grid> [-Pinclude=<regex>] [-Pjfr=true]`, SHALL be the only command that runs JMH, running the benchmarks of every subproject with a JMH source set one subproject at a time, never two benchmark JVMs at once. Without `-Ppreset` it SHALL use `smoke`; an unknown preset SHALL fail before any benchmark starts. Each preset SHALL take its forks, iterations, times and finite timeout from the harness configuration and attach the JMH GC profiler.

#### Scenario: Default and unknown preset
- **WHEN** `./gradlew jmh` runs without `-Ppreset`, and `./gradlew jmh -Ppreset=quick` runs
- **THEN** the first runs every benchmark with the `smoke` options and records `smoke` as the preset; the second fails before any benchmark JVM starts, naming `quick` and the allowed presets `smoke`, `full` and `grid`

#### Scenario: One command, never concurrent
- **WHEN** `./gradlew jmh --parallel` runs over several subprojects, and the tasks of every subproject are listed
- **THEN** no two benchmark JVMs run at the same time, no subproject registers its own JMH task, and every JMH benchmark class runs through the root command with its source unchanged

#### Scenario: Preset options
- **WHEN** a benchmark runs under the `smoke` or `grid` preset, and the harness configuration is read
- **THEN** its run record lists the preset's forks, warmup and measurement iterations, the GC profiler metrics include allocation per operation, and the `full` preset has at least three forks and longer warmup and measurement than `smoke`

#### Scenario: Run exceeds its timeout
- **WHEN** a subproject's benchmark run exceeds the preset's timeout
- **THEN** the run is stopped and the command fails, naming the subproject

### Requirement: JMH selection, JFR, and recorded results
`-Pinclude=<regex>` SHALL select benchmarks across subprojects by JMH include regex, skipping subprojects without a match and failing when nothing matches; `-Pjfr=true` SHALL add one JFR recording with the Ladybug4j events per fork, and none without it. Each run SHALL write a new `build/perf/<timestamp>/` with one JMH JSON per subproject and a run record of preset, include regex, JMH options, JDK vendor and version, JVM flags, CPU model, logical CPU count, operating system and start time.

#### Scenario: Include selects across subprojects
- **WHEN** `./gradlew jmh -Pinclude=StringKernel` runs, and `./gradlew jmh -Pinclude=NoSuchBenchmark`
- **THEN** only the `function` subproject's matching benchmarks run with no benchmark JVM for other subprojects; the second fails naming the regex and starts no benchmark JVM

#### Scenario: Run record and JFR output
- **WHEN** `./gradlew jmh -Ppreset=smoke -Pinclude=PipelineBenchmark -Pjfr=true` completes twice
- **THEN** each run has its own result directory holding the JMH JSON, a run record with every listed field, and one JFR recording per benchmark and parameter combination containing Ladybug4j query events, and the first directory is unchanged

### Requirement: Single-query profile command
`./gradlew :benchmark:profileQuery -Pdb=<path> -Pquery=<text|@file> [-Pcodegen=<interpreted|eager|tiered>] [-Pwarmups=<n>]` SHALL open the database read-only, run the warmups unrecorded, run the query once under a JFR recording, and write the recording, a JSON summary and a text summary under `build/perf/<timestamp>/`, with a finite timeout.

#### Scenario: Profile written
- **WHEN** `profileQuery` runs a supported query against a committed fixture database
- **THEN** the result directory holds the JFR recording, a JSON summary, and a text summary, and the database files are unchanged

#### Scenario: Missing argument or unsupported query
- **WHEN** `profileQuery` runs without `-Pdb` or without `-Pquery`, or with a query that fails with an unsupported-feature diagnostic
- **THEN** it fails before opening anything naming the missing property, or with that diagnostic, and writes no summary

### Requirement: Profile summary content
The profile summary SHALL report time per prepare phase; per pipeline its wall time, CPU time and worker count; time, morsels and output rows per operator type; bytes allocated during the recorded run; the top allocating types sampled by JFR; and the GC count and total pause time. It SHALL record the database path, query text, codegen mode, warmup count and JDK.

#### Scenario: Summary agrees with the profile
- **WHEN** `profileQuery` runs a scan–extend–result query that triggers no garbage collection
- **THEN** the summary's output rows per operator type equal the execution profile's, every prepare phase appears with a nonnegative time, the GC count and pause are zero, and allocated bytes are still reported

### Requirement: Engine-neutral runner protocol
Two runners SHALL follow one protocol and write one document format: the Java benchmark runner, and a stdlib-only native runner that drives the released `v0.22.1` `liblbug` through its C API after verifying the library's SHA-256 and reported version. Each SHALL be started by a root `make` target with a finite overall timeout, reject invalid arguments with exit code 2 before any fork or database open, and stay out of `./gradlew check`. Exit code 1 SHALL mean a mismatch, failure or timeout.

#### Scenario: Missing database or wrong library
- **WHEN** a runner starts without a database path or with one that does not exist, or the native library's SHA-256 differs from its pin
- **THEN** it exits with code 2 naming the missing database or both hashes, and no fork or worker starts

#### Scenario: Not part of the build gate
- **WHEN** `./gradlew check` runs in a fresh clone
- **THEN** no runner fork starts and no benchmark result document is written

### Requirement: Runner options and help
The Java runner SHALL take a database path, a query file, warm-up and measurement settings, execution modes (`interpreted`, `eager`, `tiered`), a worker count, a memory budget, an optional per-query memory limit, an optional CPU list and an output path. Its `--help` SHALL describe every option with its default from the harness configuration, the query file format with an example, and the result and load document fields; tests SHALL pin that these agree.

#### Scenario: Unknown mode
- **WHEN** the runner is asked for mode `verify` or `fast`
- **THEN** it exits with code 2 listing the accepted modes `interpreted`, `eager` and `tiered`, and no JVM is forked

#### Scenario: Help, parser, and documents agree
- **WHEN** the help text is compared with the options the runner accepts and with a written result or load document
- **THEN** every accepted option appears in the help and every option the help names is accepted, and the document's top-level and per-query fields are exactly the ones the help names

### Requirement: Memory limit and measurement-only engine options
The Java runner SHALL accept a per-query memory limit in measurement and load mode, every fork opening the database with the smaller of it and the budget, both recorded. It SHALL accept `--engine-option <name>=<value>`, described as for measurements only, for a fixed allowlist of internal settings, rejecting other names or invalid values, and an invalid limit, with code 2 before any query, and recording every option set in the result document's settings.

#### Scenario: Effective memory limit
- **WHEN** a query runs with a 24 GiB budget and a 20 GiB per-query limit, with a 4 GiB budget and an 8 GiB limit, and with `--query-memory-limit 0`
- **THEN** the effective limits are 20 GiB and 4 GiB with both values recorded, and the last exits with code 2 naming the option before any JVM starts

#### Scenario: Allowlist
- **WHEN** the runner's accepted engine options are listed, and the runner is started with `--engine-option buffer.pool=1g`
- **THEN** they are exactly `region.chunkBytes`, `join.chunkShift`, `join.hashPartitionBits`, `join.directDensity`, `join.directEnabled`, `join.vectorIdHash`, `aggregate.directorySlots`, `codegen.tieredThreshold`, `codegen.adaptiveTimeBudgetMillis`, `codegen.warmUp` (`share` or `runs`), `codegen.stageSeed`, `codegen.vectorFlavors`, `scheduler.rowsPerWorker`, `scheduler.splitEveryNodeTable`, `execution.vectorCapacity`, `database.exclusiveReads`, `work.directory`, `work.stageProfiles`, `adjacency.temporal`, `graph.timeRespecting.sourceBatch`, `graph.timeRespecting.resultForms`, `graph.timeRespecting.dominance`, `graph.parallelWalkSources`, `optimizer.rules` and `optimizer.disabledRules`, and the unknown option exits with an error naming them and runs no query

#### Scenario: Options reach every process
- **WHEN** the runner runs with `region.chunkBytes=1048576`, `scheduler.rowsPerWorker=65536`, `scheduler.splitEveryNodeTable=true`, `database.exclusiveReads=true`, `join.vectorIdHash=true`, or `adjacency.temporal=off`, or `work.directory=/tmp/work`
- **THEN** every process uses that chunk size, one worker per 65,536 source rows up to the thread count, node-scan morsels of every node table split to eight per thread, exclusive reads, the vector internal-ID hash in hash joins, temporal adjacency `OFF`, or that work directory (spilling under its `spill` subdirectory with no quota; with `work.stageProfiles=true` also one stage profile shared by every fork, which without `work.directory` is rejected), the document's settings list the option, and a rows-per-worker value outside 1 to 16,777,216, an adjacency value other than `off`, `auto` or `eager:<table.property,...>`, or a relative work directory is rejected before any query

### Requirement: Query file
A query file SHALL list named queries; each entry has a unique name, its Cypher text inline or as a path relative to the query file, and optional parameter values: a JSON integer is an `INT64`, a string a `STRING`, a Boolean a `BOOL`, `null` an untyped null, and `{"date": "YYYY-MM-DD"}` a `DATE`. A malformed file, a duplicate or empty name, an entry with both or neither text form, or an unreadable query path SHALL fail with code 2 before any fork, naming the entry.

#### Scenario: Inline and file queries
- **WHEN** a query file lists one entry with inline Cypher and one with a path to a `.cypher` file next to it
- **THEN** both queries run, and the result names them with their entry names in file order

#### Scenario: Invalid entries
- **WHEN** two entries of a query file have the same name, or an entry's query path does not exist
- **THEN** the runner exits with code 2 naming the duplicate, or the entry and the path, and no JVM is forked

#### Scenario: Typed parameter values
- **WHEN** an entry carries `{"id": 42, "name": "Ann", "flag": true, "none": null, "since": {"date": "2011-01-01"}}`
- **THEN** the query runs with `id` as `INT64`, `name` as `STRING`, `flag` as `BOOL`, `none` as an untyped null and `since` as `DATE`

### Requirement: Fork protocol
Without a client count, each combination of query, mode and fork index SHALL run in its own freshly started process (JVM or native worker) that opens the database once and prepares the query once, with no two forks alive at once. For each query every requested mode SHALL run before the next query, rotating the mode order by one position per query. The worker count SHALL bound every fork's engine threads, and the result SHALL record it. With a client count, "Load mode" applies.

#### Scenario: Modes interleaved per query
- **WHEN** a query file with queries `a` and `b` runs with modes `interpreted`, `eager` and `tiered` and one fork
- **THEN** six JVMs run one after another, never overlapping, in the order `a/interpreted`, `a/eager`, `a/tiered`, `b/eager`, `b/tiered`, `b/interpreted`

#### Scenario: Native worker count applied
- **WHEN** the native runner runs with worker count 1
- **THEN** every worker opens the database with at most one native thread, and the result records worker count 1

### Requirement: Cold measurement
Each fork SHALL time, before anything else runs in it, the database open, the preparation and the first execution until its result is fully drained, separately and as their sum, plus the first execution's time to its first batch, the launcher-measured spawn-to-exit time, and the time from spawn to just before the open (native: including interpreter start and library load). Cold timings SHALL be recorded even when warm-up never becomes stable.

#### Scenario: Cold timings reported
- **WHEN** one supported query returning several batches runs with two forks
- **THEN** its result holds two cold entries, each with nonnegative open, prepare and first-execution times and a total equal to their sum, a positive first-batch time no larger than the drain time, a positive start-to-open time, and a spawn-to-exit time no smaller than the sum of its cold phases

### Requirement: Warm-up until stable
After the cold run, a fork SHALL repeat the prepared execution for at least the minimum warm-up time, then until the last window of runs has relative spread `(max − min) / median` within the configured bound and the JIT compiled at most the configured quiet compilation time in the last configured quiet span, or until the maximum warm-up time. The native runner, and a JVM without compilation time, SHALL use the spread alone. The result SHALL record runs, time, stability and the failed condition.

#### Scenario: Stable warm-up
- **WHEN** a query's last window of warm-up runs is within the spread bound after the minimum time and the JIT compiled for at most the quiet compilation time during the last quiet span
- **THEN** warm-up ends, and the result records the warm-up as stable with its run count and time

#### Scenario: Compilation still running
- **WHEN** a query's last window is within the spread bound while compilations of about half a second each overlap on one CPU, so a whole second passes without one completing while more are queued, under a quiet span of three seconds and a quiet compilation time of 30 ms
- **THEN** warm-up continues until three seconds pass with at most 30 ms of completed compilation

#### Scenario: Warm-up never stabilizes
- **WHEN** a query's spread stays above the bound, or compilation keeps running, until the maximum warm-up time
- **THEN** warm-up ends at the maximum, measurement still runs, and the result records the warm-up as not stable with whether the spread, the compilation or both failed

### Requirement: Measured executions and statistics
After warm-up, a fork SHALL run measured executions until it has both the configured run count and minimum measurement time, stopping early only at the maximum measurement time after at least one execution. No measured execution SHALL parse, bind, plan or lower the query again. The result SHALL report run count, median, p95, mean and minimum pooled over all forks, and each fork's warm median in fork order beside them.

#### Scenario: Statistics over measured runs
- **WHEN** a query is measured with 10 runs in each of 2 forks whose times are 1-10 ns and 101-110 ns
- **THEN** its result reports 20 runs with median, p95, mean and minimum computed over exactly those 20 times, and the fork medians 5.5 ns and 105.5 ns

#### Scenario: Minimum measurement time
- **WHEN** a query whose execution takes about 3 ms is measured with 30 runs and a minimum measurement time of 5 s
- **THEN** the fork measures until 5 s have passed, and reports all executions of that time

### Requirement: Cold repeats and fixed series
Both runners SHALL accept `--cold-repeats n`, which runs `n` forks per cell that each record only the cold run with no warm-up and no measured window, and `--series n`, which times `n` consecutive executions per fork after the cold run with no warm-up stop rule and records every execution time in order.

#### Scenario: Cold-only forks and series
- **WHEN** a query runs with `--cold-repeats 3`, and with `--series 200 --forks 2`
- **THEN** the first result holds three cold records and no warm statistics; in the second each fork records 200 execution times in execution order

### Requirement: Timed window and full drain
Every Java execution, cold, warm-up and measured, SHALL export its result through the Arrow C Data stream, import it in the same JVM, read every batch, and release every batch and the stream inside its timed window, creating no Java object per row or value. A native execution's timed window SHALL span the native execution call until the native result is complete; reading every row and value for verification SHALL follow outside it.

#### Scenario: Result fully read
- **WHEN** a query returning several batches is executed by the Java runner
- **THEN** every batch is imported and released, the reported row count equals the query's row count, and no export stays live after the execution

#### Scenario: Drain allocation
- **WHEN** a drain over 50 and over 450 batches of `INT64` and `STRING` columns is measured under the steady-state allocation measurement
- **THEN** the allocated bytes per additional batch stay within a small constant that does not depend on the batch's row count

### Requirement: Result checksums
Each execution SHALL compute an order-sensitive and an order-insensitive checksum of its result from the logical values of every column and row, independent of batch boundaries, slicing and offset width. Committed test vectors SHALL pin both checksums for every exportable logical type, nulls included, and for `TIMESTAMP`, `DECIMAL` (two or more scales) and `INTERVAL`, each with a null; the Java runner and the native runner's self-test SHALL reproduce every vector whose types they can produce.

#### Scenario: Test vectors
- **WHEN** the Java checksum and the native runner's checksum self-test run over every committed test vector whose types they can produce
- **THEN** both checksums equal the committed values, and a vector of an exportable type is never skipped

#### Scenario: Batch boundaries and row order
- **WHEN** the same rows are split into batches in two different ways, and two results hold the same rows in different orders
- **THEN** both checksums are equal for the two splits, and the reordered results have equal order-insensitive and different order-sensitive checksums

### Requirement: No timing without a correct result
Every execution of a query in a fork SHALL match the cold execution's row count and order-insensitive checksum, else the query is `mismatch` for that mode with no statistics; with several modes the result SHALL state whether they agree. An unsupported-feature diagnostic SHALL give `unsupported` with its ID and no timing, an unmappable parameter value `unsupported` with the parameter-type diagnostic and no fork, any other failure `failed` with its message. None SHALL stop the remaining queries.

#### Scenario: A run differs or modes disagree
- **WHEN** one measured execution returns a different row count than its cold execution, or a query returns different order-insensitive checksums under `interpreted` and `eager`
- **THEN** the query is reported as `mismatch` for that mode without statistics, or marked inconsistent across modes, and the runner exits with code 1

#### Scenario: Unsupported query
- **WHEN** a query file holds a query that fails with an unsupported-feature diagnostic, such as a write query failing with `LBJ-parser-unsupported-clauses`, followed by a supported query
- **THEN** the first is reported as `unsupported` with that diagnostic and no timing, the second is measured, and the runner exits with code 0

#### Scenario: Parameter values
- **WHEN** a query entry carries parameter values of supported types, and another carries a fractional number, an array, or an object other than the date form
- **THEN** every execution of the first runs the prepared statement with those values and is measured; the second is reported `unsupported` with the parameter-type diagnostic naming the parameter, and no JVM is forked for it

#### Scenario: Failing query
- **WHEN** a query fails with an error that is not an unsupported-feature diagnostic
- **THEN** it is reported as `failed` with the error's message, the remaining queries still run, and the runner exits with code 1

### Requirement: Fork timeout and outcomes
Every fork SHALL carry a finite timeout, the configured default unless the run sets one; a fork that exceeds it SHALL be stopped, its query reported as `timeout` for that mode with the cold timings it completed, and the remaining forks SHALL still run. Both runners SHALL keep each fork's spec, outcome and log in `workers/<result file name without .json>/` beside the result file, so cells writing into one directory never overwrite each other's fork outcomes.

#### Scenario: Slow query
- **WHEN** a fork's query does not finish before the fork timeout
- **THEN** the fork is stopped, the query is reported as `timeout` for that mode, the next fork starts, and the runner exits with code 1

#### Scenario: Two cells side by side
- **WHEN** a one-worker cell writes `native-t1.json` and then a seven-worker cell writes `native-t7.json` into the same directory
- **THEN** the one-worker cell's fork outcomes stay in `workers/native-t1/`, unchanged by the seven-worker cell

### Requirement: Machine control
With a CPU list, both runners SHALL restrict every fork to exactly those CPUs and fail before forking when they cannot. `--drop-page-cache` SHALL sync and drop the operating system page cache before every fork, and a runner that cannot SHALL refuse to start with a usage error. The result SHALL record the CPU list, CPU model, logical CPU count and, when exposed, each usable CPU's current frequency and governor, absent otherwise.

#### Scenario: Pinned run
- **WHEN** the runner runs with CPU list `0-3` on Linux, on a machine that exposes no CPU frequency or governor
- **THEN** every fork sees exactly 4 available processors, and the result records the list `0-3`, the CPU model, and the frequency and governor as absent

#### Scenario: Control unavailable
- **WHEN** a CPU list is given and the runner cannot restrict a process to CPUs, or `--drop-page-cache` is given and the cache cannot be dropped
- **THEN** it exits with a usage error (code 2) explaining that pinning is unavailable or naming the option, and no fork starts

### Requirement: Per-fork flight recordings
With a recording directory, the Java runner SHALL start every fork with a flight recording using the JDK `profile` settings and the project's event settings, one file per fork named by query, mode and fork index. The result document SHALL mark the run as recorded, and a recorded run's timings SHALL NOT be used in a timing comparison.

#### Scenario: Recorded run
- **WHEN** one query runs in two modes with one fork and a recording directory
- **THEN** the directory holds two recordings named by query and mode, each containing the project's query events, and the document marks the run as recorded

#### Scenario: Recording directory missing
- **WHEN** the recording directory cannot be created or written
- **THEN** the runner exits with code 2 naming the directory, and no JVM is forked

### Requirement: Load mode
With a client count `n`, a runner SHALL run per mode one fresh process, under the fork timeout and with the run's normal options, that opens the database read-only once and runs `n` clients, each with its own connection, preparing every query once and running them in a per-client order derived from a fixed seed, the same in both runners. It SHALL measure for a fixed time after a warm-up time, then stop the clients within the configured load join timeout. A count below 1 SHALL fail with code 2.

#### Scenario: Several clients
- **WHEN** a query file with two queries runs in load mode with 4 clients, 2 s of warm-up and 5 s of measurement, with a worker count, a memory budget, a CPU list, and a JVM option
- **THEN** one process per mode runs with those settings, four connections execute concurrently, and the result holds every query's count of measured executions and its latency statistics

#### Scenario: Same client order in both runners
- **WHEN** the Java and the native runner run the same query file in load mode with the same seed and client count
- **THEN** each client executes the queries in the same order in both runs

#### Scenario: Invalid client count or timeout
- **WHEN** the runner is asked for 0 clients, or the load process does not finish within the fork timeout
- **THEN** the first exits with code 2 naming the client count and starts no process; the second kills the process, reports `timeout`, and exits with code 1

### Requirement: Load mode verification and timing
In load mode, every execution's row count and order-insensitive checksum SHALL equal that query's first execution in the same process, else the run is `mismatch` with no statistics. A native load execution's timed window SHALL span the execution call until the native result is complete; verification reading SHALL stay outside it, and the client's next execution SHALL start only after it.

#### Scenario: Unstable result under load
- **WHEN** one execution in load mode returns a different row count than the query's first execution
- **THEN** the run is reported as `mismatch` with no statistics, and the runner exits with code 1

#### Scenario: Verification outside the timed window
- **WHEN** a native load client executes a query with a large result
- **THEN** the recorded latency covers the execution call only, and the client reads and checks the result before its next execution starts

### Requirement: Benchmark result document
Each runner SHALL write one JSON document, whole or not at all, with schema `ladybug4j.benchmark-result/1`, `engine` (`ladybug4j` or `native`), engine version, runner settings, fork JVM version, vendor and flags, engine options, operating system, machine facts, and database path, header storage version, size and SHA-256. Per query and mode: status and, when measured, statistics, cold timings, warm-up facts, rows and both checksums. Native documents use mode `native`, JVM and codegen facts null.

#### Scenario: Complete document
- **WHEN** a run of one supported query in one mode over a committed fixture database completes
- **THEN** the document holds every field above, its storage version is 49, its database SHA-256 equals the database file's checksum, and the database files are byte-identical before and after

#### Scenario: Document written whole
- **WHEN** a run is stopped between two forks
- **THEN** the output path holds either no document or a complete earlier one, never a partial document

#### Scenario: Native document
- **WHEN** the document tests read a committed sample document with `engine` set to `native`, and a query runs natively and in Ladybug4j over the same database
- **THEN** the sample has exactly the documented fields with mode `native` and null JVM, code generation and C2 facts, and both engines' documents share the schema identifier, fields, and row count and checksum definitions

### Requirement: Code generation and JIT facts
Per query and mode the Java runner SHALL record generated regions, fallen-back regions with reasons, total compile time, cache hits, misses and timeouts, and C2 compilations of generated classes per cold, warm-up and measured phase with the time from fork start to the first. Per fork it SHALL list every JIT compilation of a generated stage method with its tier, whether it is an on-stack replacement, its machine-code size, its compile time, its end as time from fork start, and the method's bytecode length, which the engine records per method when it defines a stage class (JFR event `ladybug4j.StageMethod`, disabled unless a recording enables it). Per fork it SHALL record JIT time in warm-up and in the measured window, measured-window C2 count, deoptimizations by method and reason, most-compiled methods, compile failures and recompilation storms. Native records null.

#### Scenario: Eager and interpreted modes
- **WHEN** a query with an eligible region runs in mode `eager`, and in mode `interpreted`
- **THEN** the eager result records that region as generated with a nonzero compile time and one cache miss in the cold phase; the interpreted result records no generated region, zero compile time, no cache event, and no C2 compilation of a generated class

#### Scenario: Generated stages are hidden classes
- **WHEN** C2 compiles a generated stage class, whose name in the compilation event carries the hidden-class suffix `/0x...`
- **THEN** the C2 count of generated classes for that phase includes the compilation

#### Scenario: Compilation in the measured window and storms
- **WHEN** a method is compiled while measured executions run, and a kernel method is recompiled at the top tier more than the configured storm count in one fork
- **THEN** that fork's measured-window compilation time is above zero, a fact the JVM does not expose is recorded as absent, never as zero, and the document names the kernel method under the fork's recompilation storms

#### Scenario: Stage method compilations carry their bytecode length
- **WHEN** a query with an eligible region runs in mode `eager`
- **THEN** each listed compilation of a generated stage method has a bytecode length above zero, and the recording holds one `ladybug4j.StageMethod` event per method of each defined stage class, `run0` among them

### Requirement: Memory and process facts
Per query and mode the document SHALL hold `memory`: peak resident set size, heap bytes allocated by all threads per measured execution, GC count and time during measurement, and the native high-water mark when the public API exposes it, else null; the native runner records only peak resident set size. Per fork the Java runner SHALL record context switches over all threads with the thread count read, page faults, peak threads and safepoints. Sampling SHALL stay outside timed executions.

#### Scenario: Memory facts recorded
- **WHEN** a supported query runs in one mode over the committed fixture database, and a native run or native load run of one query completes
- **THEN** the Java result holds a peak resident set size above zero and nonnegative heap allocation per execution, GC count, and GC time; the native document holds a positive peak resident set size and null heap, GC, and native high-water facts

#### Scenario: Sampling outside the timed window
- **WHEN** measured executions run
- **THEN** no memory sampling happens between the start of an execution and the release of its result

#### Scenario: Process facts
- **WHEN** a fork runs a query with four engine workers, and a runner runs where `/proc/self/status` does not exist
- **THEN** the context switches include those of the worker threads, skipping a thread that ends while being read; without the source the context-switch and page-fault facts are absent, never zero, and the run continues

### Requirement: Execution series and windows
The Java runner SHALL record per fork every warm-up and measured execution time in order, marked by phase; past twice the configured complete series length it SHALL keep twice that length, the first length complete and a uniform sample of the rest, and say so. Per measured execution it SHALL record the times until the execute call returns, until the first batch, and until the result is drained.

#### Scenario: Warm-up curve and long series
- **WHEN** a query runs 300 warm-up and 30 measured executions in one fork, and a fork runs 50,000 executions under a configured complete series length of 10,000
- **THEN** the first document lists 330 times in execution order marked warm-up or measured; the second keeps 20,000 times, the first 10,000 complete, and records that the rest were sampled

#### Scenario: Split adds up
- **WHEN** a measured execution is recorded
- **THEN** its started, first-batch, and drained times are nonnegative, ascending, and the last equals the execution's wall time within the timer resolution

### Requirement: Measured window and slow streaks
The Java runner SHALL record per fork the wall-clock start and end of its measured executions in milliseconds since the epoch, taken outside every timed execution (the native runner records null), and both runners SHALL record per fork the share of measured executions slower than the configured slow-execution factor times that fork's median and the longest run of consecutive such executions.

#### Scenario: Window and slow streaks
- **WHEN** a query runs in one mode with one fork whose measured executions alternate in streaks between a fast time and three times that, under a configured factor of 1.5
- **THEN** its result holds one measured window whose end is not before its start, the fork's slow share is above zero, and its longest slow streak is the longest such streak

### Requirement: Load result document
A load run SHALL write one JSON document, schema `ladybug4j.load-result/1`, with the result document's run-level fields and client count, seed, warm-up and measurement times. Per mode: measured executions, executions per second, process CPU time, and executions per second per configured load window. Per query and mode: status, measured executions, executions per second, and latency p50, p95, p99, p99.9 and maximum. The native runner SHALL write it with `engine` `native`.

#### Scenario: Complete load document
- **WHEN** a load run of one mode measures for 60 seconds under a configured load window of 10 seconds
- **THEN** the document holds every field above, the per-query measured executions sum to the mode's total, and it lists six windows with their executions per second and each query's four percentiles

#### Scenario: Native load document
- **WHEN** a query file with two queries runs in native load mode with 4 clients
- **THEN** one worker process runs four native connections concurrently, and the load document has `engine` set to `native` and the same fields as the Java runner's

### Requirement: Noise rule for recorded numbers
A recorded performance number SHALL carry its spread and its session's stability verdict. A matrix session SHALL be stable for a workload when the geomean of its noise twin against its cell is within the configured median drift of 1. A number outside the acceptance rule of the comparison covering it, or from an unstable session, or uncovered with spread above the configured spread, SHALL be labelled noisy. No decision SHALL rest on a noisy number.

#### Scenario: Noisy number
- **WHEN** a query's `(p95 - median) / median` is 8 % in a stable session, under a configured spread of 5 %, and no comparison covers the number
- **THEN** the report lists the number with its spread and the label noisy, and no decision rests on it

#### Scenario: Drifting session
- **WHEN** a workload's noise twin measures a geomean of 1.06 against its cell, under a configured median drift of 3 %
- **THEN** every number of that workload in the session is labelled noisy

#### Scenario: Comparison states its own rule
- **WHEN** a comparison accepts a ratio from per-fork medians when every fork stays within its stated threshold, and one fork exceeds it
- **THEN** the report lists the numbers with their spread and the session's stability verdict, and labels that ratio noisy

### Requirement: Committed dataset manifest
A committed dataset manifest SHALL pin every dataset input: archive URLs with SHA-256 and size, the `lbug_cli` and `liblbug` assets, each Hugging Face entry's repository, revision and per-file SHA-256 and size, and the SHA-256 of each vendored schema, COPY and query file. It SHALL record native table counts per counted LDBC scale and converted prebuilt database, and each workload's native captures, but no database file bytes or hashes, which vary per build.

#### Scenario: Manifest pins the workload
- **WHEN** the manifest is read
- **THEN** each query file it lists carries a SHA-256 equal to that file's checksum in the workload provenance, and the schema and COPY files carry SHA-256 values equal to their vendored files

#### Scenario: Manifest records table counts
- **WHEN** the manifest is read
- **THEN** SF0.1 has a native row count for each of its 8 node and 23 relationship tables, the SF1 entry has an archive SHA-256 and size and a count for each table, each converted prebuilt database has a count for each table, and each relationship count comes from `MATCH (a:A)-[:R]->(b:B) RETURN COUNT(a.ID)`, which reads the CSR instead of being rewritten to `COUNT_REL_TABLE`

### Requirement: Offline manifest check in the build gate
`./gradlew check` SHALL verify the dataset manifest offline: every pin is complete and well-formed, query, schema and COPY checksums match the committed files, every capped query has its uncapped or full companion, every excluded or known-failing query names its reason, and the per-workload checks of `benchmark/workloads` pass. The check SHALL NOT use the network, a native library or binary, or any dataset file.

#### Scenario: Query file changed
- **WHEN** a vendored query file's bytes differ from the checksum the manifest records for it
- **THEN** `./gradlew check` fails naming the query file

#### Scenario: No dataset present
- **WHEN** `./gradlew check` runs in a fresh clone with no build cache
- **THEN** the dataset manifest check passes and no test reads, builds, or downloads a dataset

### Requirement: Pinned Hugging Face datasets
An optional command SHALL fetch a Ladybug-published Hugging Face dataset only when the manifest pins its repository, revision commit, and each file's SHA-256 and size, and SHALL verify every file before use. When the entry provides Parquet sources and their schema, it SHALL rebuild the database from them with the pinned `lbug_cli`, checkpoint it, and verify it as the LDBC build does.

#### Scenario: Unpinned dataset or hash mismatch
- **WHEN** the fetch command is asked for a dataset that the manifest does not pin, or a downloaded file's SHA-256 differs from its pin
- **THEN** it fails before any network access naming the dataset, or naming the file and both hashes and leaving no database

### Requirement: Prebuilt database acceptance
A prebuilt database SHALL be accepted only with storage version 49 and no WAL or shadow file, or through a pinned conversion naming its source version: a copy opened once read-write by the pinned `lbug_cli`, one read query, clean close. A converted file SHALL be verified by storage version, absent WAL and shadow files, and native table counts, never by file hash, else removed. Downloaded and converted datasets SHALL live only in the git-ignored build cache, unused by `./gradlew check`.

#### Scenario: Refused prebuilt databases
- **WHEN** a pinned prebuilt database reports a storage version other than 49 without a pinned conversion, or another version than its conversion names, or includes a `.wal` or `.shadow` file
- **THEN** the command refuses before running `lbug_cli`, naming the found and required versions or the file, and removes the download

#### Scenario: Pinned conversion
- **WHEN** a pinned prebuilt database reports the source storage version its conversion names
- **THEN** the command converts a copy with the pinned `lbug_cli`, the result reports storage version 49 with no WAL or shadow file, its native table counts match the manifest, and only the converted file remains in the git-ignored build cache, unused by `./gradlew check`

#### Scenario: Converted counts differ
- **WHEN** a converted database's native count for a table differs from the manifest
- **THEN** the command refuses naming the table and both counts, and removes the converted file

### Requirement: LDBC compatibility check command
`./gradlew :benchmark:ldbcCompatibility -Pdb=<path> [-Pthreads=<n,…>]` SHALL open the database read-only and run every table count and captured query of the SF0.1 manifest entry with 1 and 4 workers by default, print one line per query and worker count with pass, fail, excluded or known failure, exit nonzero on any failure, and carry a finite timeout. It SHALL NOT be part of `./gradlew check`.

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
The compatibility check SHALL compare an unordered query as a multiset of rendered rows. A capped distinct SHALL match its captured row count, have pairwise-distinct rows, and have every row in its uncapped companion. An ordered query SHALL match under the `processor/order-by` tie contract, using its full companion for tied runs at a window edge.

#### Scenario: Limit through a tie
- **WHEN** an ordered `LIMIT 1` query's limit cuts through a run of rows tied on its order key
- **THEN** the check accepts any row of that run that the full companion holds, and rejects a row outside it

#### Scenario: Any ten distinct rows
- **WHEN** Ladybug4j returns for a `DISTINCT ... LIMIT 10` query ten pairwise-distinct rows that all appear in the uncapped companion but differ from native's ten
- **THEN** the check reports the query as passing

### Requirement: Excluded and known-failing queries
A query the engine cannot run yet SHALL be listed in the manifest as excluded with the diagnostic ID it fails with, and passes only if it fails at prepare with that diagnostic. A query that fails at SF0.1 for a tracked reason SHALL be listed as a known failure with its reason and the follow-up that tracks it. The check SHALL fail when an excluded query stops failing with its diagnostic or a known failure passes, telling the user what to update.

#### Scenario: Listed queries still fail
- **WHEN** the check reaches an excluded query that fails at prepare with its listed diagnostic, and a known failure that still differs from its native result or fails
- **THEN** it reports them as excluded and as a known failure naming its follow-up, not as failed

#### Scenario: Listed queries become correct
- **WHEN** an excluded query no longer fails with its listed diagnostic, or a known failure matches its native result
- **THEN** the check fails and tells the user to capture and record the native result, or to remove the known-failure entry

### Requirement: Session idle-state record
A matrix run SHALL disable the CPU idle states the harness configuration names (or the plan's own list), record the idle states (names and disable flags) at its start, before every round and at its end, restore the instance's initial idle states when it ends or stops, and label each cell with the idle states it ran under through the round's machine record.

#### Scenario: Restored after a stop
- **WHEN** a matrix run that disabled C1E and C6 is stopped by the operator
- **THEN** the next start of the kit restores the recorded initial states before any round, and the record shows both changes

### Requirement: Benchmark matrix plans
The matrix kit (`benchmark/harness/matrix/matrix.py`) SHALL run committed plans (`benchmark/harness/matrix/plans/*.json`, schema `ladybug4j.matrix-plan/1`). A plan SHALL name its windows, its round count, its workloads (dataset, query file, optional parameter file and query selection) and its cells; a cell is one engine (`native`, or `ladybug4j` with a code generation mode and a named tree) on one workload at one worker count and CPU list, with optional measurement-only engine options.

#### Scenario: Cell identity
- **WHEN** a plan has a native and an interpreted Ladybug4j cell of workload `ldbc-sf1` at 1 worker
- **THEN** their identities are `ldbc-sf1-native-t1` and `ldbc-sf1-interpreted-t1`, and each writes its own result documents

### Requirement: Matrix plan offline check
An offline check in `check` SHALL reject a plan with an unknown workload, engine, mode or tree, a missing query or parameter file, two cells with the same identity, a native cell with a mode, engine options or runner arguments, a runner argument outside the memory arguments, or windows below the configured floors.

#### Scenario: Plan consistency
- **WHEN** the offline check reads a plan whose two cells differ only in their CPU list, and a plan whose warm-up minimum is 5 s under a configured floor of 10 s
- **THEN** it reports both plans, naming the shared cell identity and the warm-up floor

#### Scenario: Native cell takes no engine options
- **WHEN** a plan gives a native cell an engine option or a code generation mode
- **THEN** the offline check rejects the plan naming the cell

### Requirement: Matrix rounds
Every round SHALL run one fork of every cell of the plan, in the plan's cell order rotated by the round number and reversed on even rounds, each cell under a bound of its fork timeout times its query count, and each cell-round SHALL write its own result document.

#### Scenario: Rotation
- **WHEN** a plan has cells A, B and C
- **THEN** round 1 runs A, B, C; round 2 runs A, C, B (B, C, A reversed); and round 3 runs C, A, B

### Requirement: Matrix resumption and machine record
A results directory SHALL be resumable, keeping and skipping finished cell-rounds, and SHALL receive a `DONE.json` marker only when every round and profile ended. The kit SHALL record the machine facts (CPU model, AVX-512 presence, load average, idle states, running `perf` and Java processes) at the start, before every round and at the end.

#### Scenario: Interrupted run resumes
- **WHEN** a run of a 4-round plan is stopped during round 3 and started again on the same results directory
- **THEN** the finished cell-rounds are not run again, the unfinished ones run, and `DONE.json` appears only after round 4

### Requirement: Matrix timing windows
Both runners SHALL run every cell of a plan with the plan's warm-up minimum and maximum, run count, measuring minimum and maximum and fork timeout, which SHALL be at least the configured floors (`matrix.floor.warmupMinMillis`, `matrix.floor.runs`, `matrix.floor.measureMinMillis`), and the compile-quiescent warm-up rule of the Java runner. Native and Ladybug4j cells of one plan SHALL therefore use the same windows.

#### Scenario: Same windows on both sides
- **WHEN** a plan with a 10 s warm-up minimum, 10 runs and a 5 s measuring minimum runs a native and a Ladybug4j cell
- **THEN** both result documents record those windows

### Requirement: Matrix report against native
The matrix report (`benchmark/harness/matrix/report.py`) SHALL compute every Ladybug4j / native ratio from the native cell of the same workload and worker count in the same results directory, from the median of the per-fork warm medians of each side, and list per query both medians, both slowest-to-fastest fork-median ratios, peak RSS and heap allocation per execution.

#### Scenario: Fork spread
- **WHEN** one fork of a query measures 8 ms and another 150 ms
- **THEN** the report shows the cell's fork spread of about 19 beside its median

### Requirement: Matrix report exclusions
A query whose order-insensitive checksum or row count differs from native's, whose forks disagree among themselves, or that has no native cell SHALL be listed with the reason and kept out of every ratio and geomean of the matrix report.

#### Scenario: Disagreement with native
- **WHEN** a Ladybug4j query's checksum differs from the native cell's in the same results directory
- **THEN** the report lists both checksums and row counts, and the query is in no ratio or geomean

### Requirement: Fixed-cost and data groups
The matrix report SHALL split every workload's queries into a fixed-cost group (native warm median below a stated threshold, 2 ms by default) and a data group, and give every geomean for all queries and for each group, so that a ratio dominated by per-execution setup is never read as a ratio of work that grows with the data.

#### Scenario: Split geomean
- **WHEN** a workload has 20 queries below 2 ms native and 10 above
- **THEN** the report gives the geomean of all 30 ratios, of the 20 fixed-cost ratios and of the 10 data ratios, each with its query count

### Requirement: Same-session noise cells
A cell labelled `noise` that differs from another cell only by its label SHALL be that cell's noise twin. The report SHALL give, per noise twin, the geomean, minimum and maximum of the per-query twin ratios, and the session's stability verdict for that workload from it. A labelled cell with engine options SHALL likewise be compared with the cell of the same tree and mode without options.

#### Scenario: Noise band
- **WHEN** a plan has an interpreted 1-worker cell and its twin labelled `noise`
- **THEN** the report gives the twin/cell geomean and range over the queries both ran

#### Scenario: Switch against its default
- **WHEN** a plan has an interpreted cell and a cell labelled `vector-hash` with `join.vectorIdHash=true`, same tree and mode
- **THEN** the report gives the switched/default geomean and range, and the stability verdict ignores it

### Requirement: Warm attribution profiles
A plan's profiles SHALL run one fork per query and engine with a warm-up longer than the sampling window, and attach a sampler once the fork's worker process has run for the profile's warm time: async-profiler CPU (collapsed stacks) for a Ladybug4j worker, and `perf record` reduced to a per-symbol report for a native worker. A profile MAY also record native's `PROFILE` output and a Ladybug4j flight recording with the project's events. Every Ladybug4j profile fork SHALL start its worker JVM with `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints`, recorded in the profile's cell record, so that samples in compiled code name the inlined frame that ran; timed cells SHALL NOT carry these flags. Profiled timings SHALL NOT be used in a timing comparison.

#### Scenario: Profiled query
- **WHEN** a profile with tools `asprof-cpu` and `perf-native`, warm time 20 s and window 20 s runs query q20 on one Ladybug4j and one native cell
- **THEN** the profile directory holds `q20.cpu.collapsed` sampled from second 20 to 40 of the Ladybug4j worker and `q20.perf.txt` from the native worker, and no timing table reads them

#### Scenario: Profile forks attribute inlined frames
- **WHEN** a plan has a Ladybug4j profile cell and a timed cell of the same workload
- **THEN** the profile's cell record and its result's JVM flags list `-XX:+DebugNonSafepoints`, and the timed cell's result does not

### Requirement: Per-dataset query parameters
A workload MAY name a committed parameter file mapping dataset names to values. Before any fork, the kit SHALL replace every `{{name}}` placeholder of the query texts with the dataset's value, write the literal texts and their query file under the results directory, and give the same texts to both engines; a text that keeps a placeholder SHALL fail the run before any fork.

#### Scenario: Scale-specific person
- **WHEN** the LDBC-shaped workload runs on `ldbc-snb-sf10`
- **THEN** both engines run texts with the SF10 person of the parameter file, and the results directory holds those texts

### Requirement: Engine timing window
The Java runner SHALL record for every measured execution, beside its phase split, the time from the execute call until the result's production ended, capped by the end of the drain, and the matrix report SHALL give the fixed-cost group's geomean also from that engine window, leaving the timed window of record, the drain and its checksum check unchanged.

#### Scenario: Production ends inside the window
- **WHEN** a fork measures a query returning a few rows
- **THEN** its phase split lists one engine time per measured execution, each positive and at most that execution's drained time, and the report gives a fixed-cost engine-window geomean for its cell

### Requirement: Spill facts
Per query and mode the Java runner's `memory` SHALL hold `spillPerExecution`: the memory bytes written to spill files, the spilled runs and the bytes read back, each summed over all operators, and the largest probe-pass count of any one join build, each averaged over the measured executions; null when no measured execution recorded a profile.

#### Scenario: Spill facts recorded
- **WHEN** a query runs in the runner with spilling off
- **THEN** its document records zero spilled bytes, read-back bytes and probe passes

### Requirement: Matrix runner memory arguments
A Ladybug4j cell of a matrix plan MAY list runner memory arguments, each `--name` or `--name=value`, from `--memory-budget`, `--query-memory-limit` and `--no-execution-region`; each of its forks SHALL start the runner with them.

#### Scenario: Runner memory arguments
- **WHEN** a Ladybug4j cell lists `--memory-budget=1g` and `--no-execution-region`
- **THEN** each of its forks starts the runner with `--memory-budget 1g --no-execution-region`

### Requirement: Compile timeline of a fork
The Java runner SHALL list per fork every JIT compilation of a generated method (method, tier level, on-stack replacement, success, code size, inlined bytes, duration, end time from fork start) and every compile request of a query region (pipeline, first operator, cache status, whether a class was generated, class bytes, render, compile and queue-wait time, end time from fork start); a fixed series SHALL record each run's start from fork start on the same clock. Native records null.

#### Scenario: Eager compile timeline
- **WHEN** a query with an eligible region runs in mode `eager` in one fork
- **THEN** the fork lists at least one region compile request with positive class bytes, and every listed compilation of a generated method has a positive end time from fork start

#### Scenario: Series run starts
- **WHEN** a fixed series of 22 runs is measured in one fork
- **THEN** the fork lists 22 run starts from fork start, the first positive and the last after the first

### Requirement: Query profiles of chosen runs
The Java runner SHALL keep per fork the rendered query profile (one line per operator with its counters) of the cold run and the first measured run, or for a fixed series of runs 1, 5, 20 and the last, each labelled by its run. Rendering SHALL happen outside every timed window. Native records null.

#### Scenario: Cold and first measured profile
- **WHEN** a query runs in one mode with warm-up and measured executions in one fork
- **THEN** the fork keeps two profiles labelled `cold` and `measured`, and the measured one names the plan's operators

#### Scenario: Series profiles
- **WHEN** a fixed series of 22 runs is measured in one fork
- **THEN** the fork keeps profiles labelled `cold`, `run-1`, `run-5`, `run-20` and `run-22`, in that order
