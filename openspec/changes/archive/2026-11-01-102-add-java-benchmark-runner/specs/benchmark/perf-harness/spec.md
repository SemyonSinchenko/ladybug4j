# Spec Delta

## ADDED Requirements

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
A query file SHALL list named queries; each entry has a unique name, its Cypher text either inline or as a path relative to the query file, and optional parameter values. A malformed file, a duplicate or empty name, an entry with both or neither text form, or an unreadable query path SHALL fail before any JVM is forked, naming the entry.

#### Scenario: Inline and file queries
- **WHEN** a query file lists one entry with inline Cypher and one with a path to a `.cypher` file next to it
- **THEN** both queries run, and the result names them with their entry names in file order

#### Scenario: Duplicate name
- **WHEN** two entries of a query file have the same name
- **THEN** the runner exits with code 2 naming the duplicate, and no JVM is forked

#### Scenario: Missing query path
- **WHEN** an entry's query path does not exist
- **THEN** the runner exits with code 2 naming the entry and the path, and no JVM is forked

### Requirement: One fresh JVM per query, mode and fork
Each combination of query, execution mode and fork index SHALL run in its own freshly started JVM, which opens the database once and prepares the query once. The runner SHALL run these JVMs one at a time. For each query it SHALL run every requested mode before the next query starts, rotating the mode order by one position from one query to the next.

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
After the cold execution, a fork SHALL warm up by repeating the prepared execution for at least the minimum warm-up time, then until the relative spread `(max − min) / median` of the last window of runs is at most the configured bound, or the maximum warm-up time is reached. The result SHALL record the warm-up runs, time, and whether it ended stable.

#### Scenario: Stable warm-up
- **WHEN** a query's last window of warm-up runs has a relative spread within the bound after the minimum time
- **THEN** warm-up ends, and the result records the warm-up as stable with its run count and time

#### Scenario: Warm-up never stabilizes
- **WHEN** a query's spread stays above the bound until the maximum warm-up time
- **THEN** warm-up ends at the maximum, measurement still runs, and the result records the warm-up as not stable

### Requirement: Measured executions and statistics
After warm-up, a fork SHALL run the configured number of measured executions, stopping early only when the maximum measurement time is reached after at least one execution. Each measured time SHALL span from the start of execution until the result is fully drained and released. The result SHALL report run count, median, p95, mean and minimum over the measured runs of all forks.

#### Scenario: Statistics over measured runs
- **WHEN** a query is measured with 10 runs in each of 2 forks
- **THEN** its result reports 20 runs, and its median, p95, mean and minimum are computed over exactly those 20 times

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
Each execution SHALL compute an order-sensitive checksum and an order-insensitive checksum of its result from the logical values of every column and row, independent of batch boundaries, slicing and offset width. Committed test vectors SHALL pin both checksums for every exportable logical type, nulls included, so another engine's runner can reproduce them.

#### Scenario: Test vectors
- **WHEN** the checksum is computed over each committed test vector
- **THEN** both checksums equal the committed values

#### Scenario: Batch boundaries do not matter
- **WHEN** the same rows are split into batches in two different ways
- **THEN** both checksums are equal for the two splits

#### Scenario: Row order
- **WHEN** two results hold the same rows in different orders
- **THEN** their order-insensitive checksums are equal and their order-sensitive checksums differ

### Requirement: Correctness gates timing
Every execution of a query in a fork SHALL produce the same row count and order-insensitive checksum as the fork's cold execution; otherwise the query SHALL be reported as `mismatch` for that mode with no timing statistics. When several modes run, the result SHALL state for each query whether row count and order-insensitive checksum agree across all modes.

#### Scenario: A run differs
- **WHEN** one measured execution of a query returns a different row count than its cold execution
- **THEN** the query is reported as `mismatch` for that mode, no median or other statistic is reported for it, and the runner exits with code 1

#### Scenario: Modes disagree
- **WHEN** a query returns different order-insensitive checksums under `interpreted` and `eager`
- **THEN** the result marks the query as inconsistent across modes, and the runner exits with code 1

### Requirement: Unsupported and failing queries
A query whose preparation or execution fails with an unsupported-feature diagnostic SHALL be reported as `unsupported` with that diagnostic ID and no timing. A query with parameter values SHALL be reported as `unsupported` with the client-session parameter diagnostic while parameters cannot be bound. Any other failure SHALL be reported as `failed` with its message. Neither SHALL stop the remaining queries.

#### Scenario: Unsupported query
- **WHEN** a query file holds a query that fails with `LBJ-processor-intersect` followed by a supported query
- **THEN** the first is reported as `unsupported` with `LBJ-processor-intersect` and no timing, the second is measured, and the runner exits with code 0

#### Scenario: Parameterized query
- **WHEN** a query entry carries parameter values
- **THEN** it is reported as `unsupported` with `LBJ-main-client-parameters` and no timing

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
The runner SHALL write one JSON document with a schema identifier, `engine` set to `ladybug4j`, the engine version, the runner settings, the JVM version, vendor and flags of the forks, the engine options, the operating system, the machine facts, and the database path, header storage version, size and SHA-256. Per query and mode it SHALL hold the status and, when measured, the statistics, cold timings, warm-up facts, rows and both checksums.

#### Scenario: Complete document
- **WHEN** a run of one supported query in one mode completes
- **THEN** the document holds every field above, its storage version is 49, and its database SHA-256 equals the database file's checksum

#### Scenario: Document written whole
- **WHEN** a run is stopped between two forks
- **THEN** the output path holds either no document or a complete earlier one, never a partial document

#### Scenario: Database unchanged
- **WHEN** a run over a committed fixture database completes
- **THEN** the database files are byte-identical before and after

### Requirement: Code generation facts per query and mode
Per query and mode, the result SHALL record the regions that ran generated, the regions that fell back with their reasons, the total compile time, the cache hits, misses and timeouts, and the C2 compilations of generated classes, split into cold, warm-up and measured phases, with the time from the fork's start to the first one.

#### Scenario: Eager mode compiles
- **WHEN** a query with an eligible region runs in mode `eager`
- **THEN** its result records that region as generated with a nonzero compile time and one cache miss in the cold phase

#### Scenario: Interpreted mode compiles nothing
- **WHEN** a query runs in mode `interpreted`
- **THEN** its result records no generated region, zero compile time, no cache event, and no C2 compilation of a generated class

### Requirement: Runner help describes its formats
The runner's `--help` SHALL describe the options with their defaults, the query file format with an example, and the fields of the result document. Tests SHALL pin that every documented option is accepted and that a result document has exactly the documented top-level fields.

#### Scenario: Help and parser agree
- **WHEN** the help text is compared with the options the runner accepts
- **THEN** every option the runner accepts appears in the help, and every option the help names is accepted

#### Scenario: Help and document agree
- **WHEN** a result document is written
- **THEN** its top-level fields and per-query fields are exactly the ones the help names
