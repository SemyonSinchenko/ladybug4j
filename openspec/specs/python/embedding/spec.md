# embedding Specification

## Purpose

The companion Python package `ladybug4j`: how it embeds the Ladybug4j JVM in the Python process, how the JVM is checked, started, logged and shut down, and the upstream-shaped public API that returns query results as zero-copy Arrow without exposing any Java object, exception or output to the Python caller.

## Requirements

### Requirement: Package layout and vendored jar
The package SHALL be a pure-Python package under `python/` that carries the distributable jar of the same build inside the package. The jar SHALL be placed there by a build task, never downloaded or located at runtime outside the installed package. Building the package without the vendored jar SHALL fail.

#### Scenario: Installed package carries the jar
- **WHEN** the package wheel is built by the standard command and installed into a fresh environment
- **THEN** the installed package contains exactly one `ladybug4j-<version>-all.jar`, byte-identical to the jar built from the same tree, and nothing is fetched when the JVM starts

#### Scenario: Jar missing at runtime
- **WHEN** the package is imported from a source tree whose jar was never vendored and a database is opened
- **THEN** opening fails before the JVM starts with error code `LBJ-python-jar-missing` naming the expected jar path and the build task that vendors it

### Requirement: Locked Python dependencies
The package's runtime, optional and test dependencies SHALL be pinned to exact versions in committed lockfiles that carry the hash of every distribution, and installation from them SHALL use hash checking. Runtime dependencies SHALL be JPype1 and pyarrow; pandas, polars, and Textual (the `tui` extra) SHALL be optional extras.

#### Scenario: Hash-checked install
- **WHEN** the standard Python test command creates its environment
- **THEN** every package is installed from the committed lockfile with hash checking enabled, and an install of a distribution whose hash is not listed fails

#### Scenario: Optional dependency absent
- **WHEN** `get_as_df()` or `get_as_pl()` is called in an environment without pandas or polars respectively
- **THEN** the call fails with error code `LBJ-python-optional-dependency` naming the missing package and the extra that installs it, and the result stays readable

#### Scenario: Library use without the TUI extra
- **WHEN** the package is installed without the `tui` extra
- **THEN** importing `ladybug4j` and running queries works, and Textual is not installed

### Requirement: Bridge layering
Only the bridge module SHALL import `jpype`, and the only Java classes it SHALL name are the client session facade and its client exception. The public modules SHALL reach Java only through the bridge, and SHALL hand no Java object to the caller. A pytest architecture check SHALL enforce both rules over the package source.

#### Scenario: Forbidden import
- **WHEN** a package module other than the bridge imports `jpype` or any `jpype` submodule
- **THEN** the architecture check fails naming the module and the import

#### Scenario: Forbidden Java class
- **WHEN** the bridge names a Java class other than the client session facade and the client exception
- **THEN** the architecture check fails naming the class

#### Scenario: Public values are Python or Arrow
- **WHEN** every public function and method of the package is called on a fixture database
- **THEN** each returns `None`, a Python built-in value, a package object, or a pyarrow, pandas, or polars object, and never a JPype proxy

### Requirement: Errors are Python errors
Every failure the package raises SHALL be an instance of one package error base class carrying a stable code, a message, and a source span or none. No Java exception type, JPype exception type, or Java stack trace SHALL reach the caller. A failure without a client code SHALL get a package code, and its message SHALL name the per-process log directory.

#### Scenario: Syntax error with span
- **WHEN** a query with a syntax error is executed
- **THEN** the raised error is a package query error whose code is `LBJ-client-parser`, whose message is the native parser text, and whose span is the client error's code-point span

#### Scenario: Unsupported feature
- **WHEN** a query using an unsupported clause is executed
- **THEN** the raised error is a package unsupported-feature error whose code is that feature's stable diagnostic

#### Scenario: Error during streaming
- **WHEN** a result's stream fails after the first batch, for example because an evaluation error happened on a later row
- **THEN** reading the next batch raises a package error whose code is the stable diagnostic at the start of the stream's error text, and not a pyarrow error

#### Scenario: Unexpected Java failure
- **WHEN** a bridge call fails with a Java throwable that is not a client exception, including a JVM error
- **THEN** the raised error has code `LBJ-python-java-error`, its message names the Java type and the log directory, it has no Java cause or traceback attached, and the Java stack trace is written to the Python log of that directory

### Requirement: Java runtime is checked before the JVM starts
Before starting the JVM, the package SHALL check without starting any process that `JAVA_HOME` is set and names a JDK installation for the running platform whose feature release is 25 and which contains the `jdk.incubator.vector` module, and that the platform is little-endian x86-64 Linux. Each failed check SHALL raise its own error code with what was found and what is required.

#### Scenario: JAVA_HOME unset
- **WHEN** a database is opened in a process whose `JAVA_HOME` is unset or empty and whose JVM has not started
- **THEN** opening fails with `LBJ-python-java-home-unset`, the message says that `JAVA_HOME` must point to a JDK 25, and no JVM is started

#### Scenario: JAVA_HOME is not a JDK
- **WHEN** `JAVA_HOME` names a directory without the JVM shared library or without a `release` file
- **THEN** opening fails with `LBJ-python-java-home-invalid` naming the directory and the missing file

#### Scenario: Wrong Java version
- **WHEN** `JAVA_HOME` names a JDK whose feature release is 21 or 26
- **THEN** opening fails with `LBJ-python-java-version` naming the found version and the required release 25, and no `UnsupportedClassVersionError` or other Java text is shown

#### Scenario: Vector module missing
- **WHEN** `JAVA_HOME` names a JDK 25 runtime image that does not contain `jdk.incubator.vector`
- **THEN** opening fails with `LBJ-python-vector-module-missing`

#### Scenario: Unsupported platform
- **WHEN** the package runs on a platform other than little-endian x86-64 Linux
- **THEN** opening fails with `LBJ-python-platform` naming the platform found

### Requirement: JVM starts once with the published options
The JVM SHALL start at most once per process, on the first explicit start or on the first database open, with a class path of the vendored jar followed only by JPype's own support jar, and every option listed by the jar's required-options resource, read from the jar without starting a JVM. The JVM SHALL NOT install its own handlers for interrupt and termination signals. After start, the engine's startup validation SHALL run before any database opens.

#### Scenario: Options come from the jar
- **WHEN** the JVM is started by the package
- **THEN** its input arguments contain every line of the jar's required-options resource, and its class path is the vendored jar followed only by JPype's support jar `org.jpype.jar`

#### Scenario: Engine validation failure
- **WHEN** the engine's startup validation fails after the JVM started
- **THEN** the start fails with the validation's stable client code and message, and no database opens in that process

#### Scenario: Ctrl-C is handled by Python
- **WHEN** the process receives SIGINT while the JVM is running and no query is in progress
- **THEN** Python raises `KeyboardInterrupt` in the main thread, and the JVM keeps running

### Requirement: Start configuration is fixed for the process
A start SHALL be described by its configuration: log directory, log level, process memory limit, and extra JVM options. A later start, explicit or implicit, with an equal configuration SHALL do nothing. A start with a different configuration, or any start after a JVM was started in the process by other code, SHALL fail and leave the running JVM unchanged.

#### Scenario: Start twice with the same configuration
- **WHEN** the JVM is started and then started again with the same configuration
- **THEN** the second call returns without error and the JVM is unchanged

#### Scenario: Start twice with different flags
- **WHEN** the JVM is started and then started again with different extra JVM options, log level, or process memory limit
- **THEN** the second call fails with `LBJ-python-jvm-already-started`, its message lists the running and the requested configuration, and the running JVM is unchanged

#### Scenario: JVM started by other code
- **WHEN** a JVM was started in the process through JPype by other code and the package is then asked to start
- **THEN** the call fails with `LBJ-python-jvm-foreign`

#### Scenario: Extra option that sets the class path
- **WHEN** a start requests an extra JVM option that sets the class path or one of the options the package manages itself
- **THEN** the start fails with `LBJ-python-invalid-argument` naming the option, and no JVM starts

#### Scenario: Extra option that sizes memory
- **WHEN** a start requests an extra JVM option that sets the heap size, the direct memory size, or the JVM's physical memory assumptions, such as `-Xmx2g`, `-Xms1g`, `-XX:MaxDirectMemorySize=1g`, or `-XX:MaxRAMPercentage=50`
- **THEN** the start fails with `LBJ-python-invalid-argument` naming the option and pointing to the process memory limit, and no JVM starts

### Requirement: Process memory limit is split by the package
A start SHALL derive all memory sizing from one process memory limit, by default 80 % of the container-aware physical memory. The heap SHALL be a quarter of the limit, at least 256 MiB and at most 8 GiB; 128 MiB SHALL be reserved for JVM overhead; the rest SHALL be the data budget. The JVM SHALL start with `-Xmx` set to the heap and `-XX:MaxDirectMemorySize` set to the data budget.

#### Scenario: Split of 4 GiB
- **WHEN** the JVM is started with a process memory limit of 4 GiB
- **THEN** its input arguments contain `-Xmx1073741824` and `-XX:MaxDirectMemorySize=3087007744`, and a database opened in that process has a memory budget of 3,087,007,744 bytes (4,096 − 1,024 − 128 MiB)

#### Scenario: Heap bounds
- **WHEN** the JVM is started with a process memory limit of 512 MiB, and in another process with 64 GiB
- **THEN** the heap is 256 MiB in the first and 8 GiB in the second

#### Scenario: Default limit
- **WHEN** a database is opened without an explicit start
- **THEN** the process memory limit is 80 % of the container-aware physical memory and the split above applies to it

### Requirement: Memory limit is validated before the JVM starts
A process memory limit larger than the container-aware physical memory, or whose data budget is below the minimum budget published in the jar, SHALL fail with `LBJ-python-invalid-argument` before the JVM starts. The minimum SHALL be read from the jar without starting a JVM.

#### Scenario: Limit too small
- **WHEN** a start requests a process memory limit whose data budget is below the published minimum
- **THEN** the start fails with `LBJ-python-invalid-argument` stating the smallest accepted limit, and no JVM starts

#### Scenario: Limit above physical memory
- **WHEN** a start requests a process memory limit larger than the container-aware physical memory
- **THEN** the start fails with `LBJ-python-invalid-argument` stating the requested and the available bytes, and no JVM starts

### Requirement: JVM start failures are explained
A failure while starting the JVM itself SHALL raise `LBJ-python-jvm-start-failed` with a message that names the log file holding the JVM's own output. Text the JVM writes to the process's standard streams during start SHALL go to that log file and not to the terminal.

#### Scenario: Invalid extra option
- **WHEN** a start requests an extra option the JVM rejects, such as `-Xmx-1`
- **THEN** the start fails with `LBJ-python-jvm-start-failed` naming the startup log file, that file contains the JVM's message, and nothing was written to the process's standard error

### Requirement: Per-process logs
Each started JVM SHALL write its logs into a new directory, unique to the process, under the configured log directory, by default `.lb4j-logs` in the current working directory. The directory SHALL hold the engine log at the configured level, the JVM's own log, the JVM startup output, any JVM crash report, and the package's Python log. No Java or JVM text SHALL appear on the process's standard output or standard error.

#### Scenario: Default location and level
- **WHEN** a database is opened without an explicit start in a working directory without `.lb4j-logs`
- **THEN** `.lb4j-logs/<process directory>/` is created, its engine log records at level `INFO` and above, and the process's standard output and standard error stay empty

#### Scenario: Two processes do not share a directory
- **WHEN** two processes start the JVM with the same log directory
- **THEN** each writes into its own subdirectory, and neither file is written by both

#### Scenario: Configured level
- **WHEN** the JVM is started with log level `DEBUG`
- **THEN** engine records at debug level appear in the engine log, and with level `WARNING` no `INFO` record appears

#### Scenario: Unknown level
- **WHEN** a start requests a log level other than `DEBUG`, `INFO`, `WARNING`, `ERROR`, or `OFF`
- **THEN** the start fails with `LBJ-python-invalid-argument` before the JVM starts

### Requirement: Shutdown refuses while exports are live
An explicit shutdown SHALL refuse with `LBJ-python-shutdown-refused` while the process-wide live-export count is non-zero or a package database is open, naming which. Otherwise it SHALL shut the JVM down. Every later call that needs the JVM SHALL fail with `LBJ-python-jvm-shut-down`.

#### Scenario: Shutdown with a live table
- **WHEN** a result was read into a pyarrow table that is still referenced, its database is closed, and shutdown is requested
- **THEN** shutdown fails with `LBJ-python-shutdown-refused` stating the live-export count, and the table stays readable

#### Scenario: Shutdown after release
- **WHEN** every database is closed and every exported array is released, and shutdown is requested
- **THEN** shutdown succeeds within a bounded time, and a later database open fails with `LBJ-python-jvm-shut-down`

### Requirement: Interpreter exit is quiet
At interpreter exit the JVM SHALL be destroyed by JPype's exit hook. From the package's own exit hook on, which runs before JPype's, the process's standard error SHALL point to a file in the per-process log directory, so release warnings of arrays that outlive the JVM land there.

#### Scenario: Interpreter exit with live arrays
- **WHEN** a Python process exits normally while it holds imported arrays of an open and of a closed database
- **THEN** the process exits with status zero within its timeout, without a crash report, and with nothing written to standard error by the JVM

### Requirement: Upstream-shaped public API
The package SHALL offer `Database(path, *, threads=None, codegen=None)` with `memory_status()`, `catalog()`, and `completions(text, cursor)`, `Connection(database)` with `execute(query, parameters=None, *, profile=False)` returning a `QueryResult`, `explain(query, codegen=False)`, and `interrupt()`, and on `QueryResult` the methods `get_column_names()`, `get_as_arrow(chunk_size=None)`, `get_as_df()`, `get_as_pl()`, `read_next_batch()`, `get_profile()`, and `close()`. `Database`, `Connection`, and `QueryResult` SHALL be context managers whose exit closes them, and close SHALL be idempotent.

#### Scenario: Query to Arrow
- **WHEN** a supported query is executed on a committed fixture database and read with `get_as_arrow()`
- **THEN** the returned `pyarrow.Table` has the result's column names and types under the Arrow export mapping and the hand-checked rows

#### Scenario: Context managers close in order
- **WHEN** a database, a connection, and a result are opened in nested `with` blocks and the blocks exit
- **THEN** the result, connection, and database are closed, the session's `CLIENT_RESULTS` holders are gone, and a table read inside the blocks stays readable

#### Scenario: Parameters
- **WHEN** `execute("MATCH (p:Person) WHERE p.ID = $id RETURN p.ID", {"id": 42})` is called on a committed fixture database
- **THEN** the result holds the row for `ID` 42, while `None` and an empty mapping run a query without parameters as before

### Requirement: Database engine options
`Database` SHALL accept the keyword options `threads`, `codegen`, `optimizer_rules`, `spill_dir` and `max_spill`. `threads` SHALL be a positive worker count, by default the engine default. `codegen` SHALL be one of `interpreted`, `eager`, `tiered`, `adaptive`, and `verify`, by default the engine's default mode (today `interpreted`), where `adaptive` compiles a query part in the background once it has run, and `verify` is eager compilation with scalar verification. `optimizer_rules` SHALL be a list of opt-in rule names to switch on, by default none. `spill_dir` SHALL be a path, by default none, that turns spilling on; `max_spill` SHALL be a non-negative byte count or a size text as for `--max-spill`, by default no quota, and SHALL be given only with `spill_dir`. Invalid values SHALL fail with `LBJ-python-invalid-argument` before anything is opened.

#### Scenario: Options reach the engine
- **WHEN** a database is opened with `threads=2` and `codegen="interpreted"`
- **THEN** its queries run with two workers and without compiled stages

#### Scenario: Default codegen mode
- **WHEN** a database is opened without the `codegen` option
- **THEN** its queries run in the engine's default mode, today without compiled stages, as with `codegen="interpreted"`

#### Scenario: Adaptive codegen mode
- **WHEN** a database is opened with `codegen="adaptive"`
- **THEN** opening succeeds and its queries run in the engine's adaptive mode

#### Scenario: Invalid codegen mode
- **WHEN** a database is opened with `codegen="fast"`
- **THEN** opening fails with `LBJ-python-invalid-argument` listing the accepted modes, and no session is opened

#### Scenario: Opt-in optimizer rules
- **WHEN** a database is opened with `optimizer_rules=["TimeRespectingOrderedSteps"]`, and another with `optimizer_rules=["NoSuchRule"]`
- **THEN** the first opens with that rule switched on, and the second fails with `LBJ-python-invalid-argument` listing the opt-in rules, and no session is opened

#### Scenario: Spill options
- **WHEN** a database is opened with `spill_dir` naming a writable directory and `max_spill="1G"`, another with `max_spill="1G"` and no `spill_dir`, and another with `spill_dir` naming a regular file
- **THEN** the first opens with spilling on and a quota of 1,073,741,824 bytes, and the other two fail with `LBJ-python-invalid-argument` naming the option, and no session is opened

### Requirement: Results are forward-only streams
A `QueryResult` SHALL hold the query's exported stream from `execute` until it is read to its end or closed. It SHALL be read at most once, either whole by `get_as_arrow`, `get_as_df`, or `get_as_pl`, or batch by batch by `read_next_batch`. A whole read after any read, and `read_next_batch` after a whole read, SHALL fail with `LBJ-python-result-consumed`. Closing an unread or partly read result SHALL cancel its query and release its stream.

#### Scenario: Second read
- **WHEN** `get_as_arrow()` is called twice on the same result
- **THEN** the second call fails with `LBJ-python-result-consumed`, and the first table is unaffected

#### Scenario: Mixed reads
- **WHEN** `read_next_batch()` returned one batch and `get_as_arrow()` is called, or `get_as_arrow()` returned and `read_next_batch()` is called
- **THEN** the second call fails with `LBJ-python-result-consumed`, and what was read is unaffected

#### Scenario: Close an unread result
- **WHEN** a result of a multi-batch query is closed before it is read
- **THEN** its query is cancelled, and `CLIENT_RESULTS` current bytes return to their value before the query

#### Scenario: Read after database close
- **WHEN** the result's database is closed before the result is read
- **THEN** reading fails with a package error carrying `LBJ-processor-execution-cancelled`

### Requirement: Arrow results are imported zero-copy
`get_as_arrow` SHALL return the exported batches as the table's chunks without copying buffers. A positive `chunk_size` SHALL split larger batches into zero-copy slices of at most that many rows and never merge batches. A `chunk_size` of `0` or `-1` SHALL return one chunk, which pyarrow builds by copying. Tables SHALL stay valid after the result, connection, and database are closed.

#### Scenario: Buffers are not copied
- **WHEN** an `INT64` and `STRING` result is read with `get_as_arrow()`
- **THEN** the table has one chunk per exported batch, and the addresses of its buffers are the addresses the stream handed out

#### Scenario: Chunk size slices
- **WHEN** a result whose batches have more than 1,000 rows is read with `get_as_arrow(1000)`
- **THEN** every chunk has at most 1,000 rows, the rows are in the stream's order, and no chunk spans two batches

#### Scenario: Table outlives its database
- **WHEN** a table is read, then the result, connection, and database are closed, and the table is read again
- **THEN** every value is unchanged, and the result's bytes return to `CLIENT_RESULTS` only when the table is released

### Requirement: Import ownership
The package SHALL allocate only the `ArrowArrayStream` base struct, have Java fill it, and import it into pyarrow in the same call. When the import fails after Java filled the struct, the package SHALL call the struct's `release`. The package SHALL NOT keep any address after the import call returns.

#### Scenario: Import failure releases the stream
- **WHEN** the pyarrow import of a filled stream struct is made to fail
- **THEN** the package calls the struct's `release`, raises `LBJ-python-arrow-import`, and the live-export count returns to its value before the export

#### Scenario: Export failure leaves nothing to release
- **WHEN** the Java export fails
- **THEN** the struct's `release` member is still null, nothing is released, and the client error is raised

### Requirement: Java calls do not hold the GIL
Every call into Java and every read of an exported stream SHALL run without holding the GIL, so other Python threads make progress while a query runs or a batch is awaited. Databases, connections, and results SHALL be usable from several Python threads.

#### Scenario: Other threads progress during a query
- **WHEN** one Python thread runs a query that takes at least one second and another thread increments a counter in a loop
- **THEN** the counter advances during the query

#### Scenario: Concurrent queries from threads
- **WHEN** four Python threads each execute and read a query on one connection at the same time
- **THEN** every thread gets its hand-checked rows

### Requirement: KeyboardInterrupt cancels the query
A `KeyboardInterrupt` raised in the main thread while it waits for `execute` or for a result read SHALL cancel the query and wait for it to stop within a bounded time, then release the result and re-raise the `KeyboardInterrupt`. If the query does not stop in time, the package SHALL raise `LBJ-python-cancel-timeout` instead and the query SHALL release its state when it ends.

#### Scenario: Interrupt during execute
- **WHEN** SIGINT arrives while the main thread waits in `execute` for a long-running query
- **THEN** `KeyboardInterrupt` is raised within the bound, the query is cancelled, and no `CLIENT_RESULTS` holder of it remains

#### Scenario: Interrupt during a read
- **WHEN** SIGINT arrives while the main thread waits in `get_as_arrow` for the next batch
- **THEN** `KeyboardInterrupt` is raised within the bound, the stream is released, and the live-export count returns to its value before the query

### Requirement: Bridge stress coverage
The pytest suite SHALL exercise, with fixed seeds and bounded timeouts: arrays released in random order relative to their stream, arrays released from foreign Python threads, arrays released only by garbage collection, interpreter exit with live arrays, cancellation during a batch read, and the start-twice error. Each SHALL end with the live-export count back at its baseline, except the exit case, which checks the child's exit.

#### Scenario: Random release order
- **WHEN** a multi-batch result is read and its arrays and stream are released in a seeded random order, many times
- **THEN** every run returns the live-export count and `CLIENT_RESULTS` current bytes to their baselines

#### Scenario: Release by garbage collection
- **WHEN** the only references to imported tables are dropped and garbage collection runs
- **THEN** the live-export count returns to its baseline without any explicit close

#### Scenario: Release from foreign threads
- **WHEN** the batches of one result are handed to several Python threads that drop them concurrently
- **THEN** the live-export count returns to its baseline and no error is logged

#### Scenario: Release tests stream several batches
- **WHEN** a release-order or mid-stream cancellation test reads a result smaller than one worker's share of rows
- **THEN** it runs on a test database with several threads and one row per worker, so its result streams in several batches, and it fails if the result arrives in one batch

### Requirement: Connection interrupt
`Connection.interrupt()` SHALL request cancellation, from any thread and without waiting, of every query of the connection that is in `execute` or whose result was not read to its end. It SHALL close nothing: an interrupted `execute` or result read SHALL raise `QueryCancelledError` with `LBJ-processor-execution-cancelled`, batches already read SHALL stay valid, and later queries SHALL run normally.

#### Scenario: Interrupt during execute
- **WHEN** one thread waits in `execute` for a query that blocks in the engine and another thread calls `interrupt()`
- **THEN** `interrupt()` returns without waiting for the query, the `execute` raises `QueryCancelledError` with `LBJ-processor-execution-cancelled` within the bound, and no `CLIENT_RESULTS` holder of the query remains

#### Scenario: Interrupt a partly read result
- **WHEN** one batch of a multi-batch result was read with `read_next_batch()`, `interrupt()` is called, and `read_next_batch()` is called again
- **THEN** the second read raises `LBJ-processor-execution-cancelled`, the first batch keeps its values, and closing the result returns `CLIENT_RESULTS` current bytes to their value before the query once the batch is released

#### Scenario: Interrupt with nothing running
- **WHEN** `interrupt()` is called on a connection with no running query and no unread result, and a supported query is executed afterwards
- **THEN** the call has no effect and the query returns its hand-checked rows

#### Scenario: Only the connection's queries
- **WHEN** two connections of one database each have an unread result and `interrupt()` is called on the first
- **THEN** only the first connection's result fails on its next read; the second reads all its rows

#### Scenario: Closed connection
- **WHEN** `interrupt()` is called on a closed connection
- **THEN** it does nothing and raises no error

### Requirement: Batch-by-batch reads
`QueryResult.read_next_batch()` SHALL return the next exported batch of the stream as a `pyarrow.RecordBatch` without copying its buffers, and `None` once the stream ended, after which the result is closed and every further call returns `None`. Batches SHALL stay valid after the result, connection, and database are closed.

#### Scenario: Batches in order
- **WHEN** a multi-batch result is read with `read_next_batch()` until it returns `None`
- **THEN** the concatenated batches equal `get_as_arrow()` of the same query on a fresh result, each batch's buffer addresses are those the stream handed out, and the result is closed

#### Scenario: End is sticky
- **WHEN** `read_next_batch()` is called again after it returned `None`
- **THEN** it returns `None` and raises nothing

#### Scenario: Read after close
- **WHEN** a result is closed before its stream ended and `read_next_batch()` is called
- **THEN** the call raises `QueryCancelledError` with `LBJ-processor-execution-cancelled`

#### Scenario: Interrupt during a batch read
- **WHEN** SIGINT arrives while the main thread waits in `read_next_batch()` for the next batch
- **THEN** `KeyboardInterrupt` is raised within the bound and the stream is released, as for the other reads

### Requirement: Database memory status
`Database.memory_status()` SHALL return the database's memory-status table as a `pyarrow.Table` with the columns `section`, `name`, `pool`, `metric`, and `value`, holding the budget, per-pool, and per-holder rows of the engine. The table SHALL stay valid after the database is closed. A closed database SHALL raise `LBJ-python-database-closed`.

#### Scenario: Budget and pools
- **WHEN** `memory_status()` is called on a database opened with a known data budget
- **THEN** the table has one `BUDGET` row with metric `budget_bytes` equal to that budget, and one `POOL` row with metric `current_bytes` for `CLIENT_RESULTS`

#### Scenario: An unread result is visible
- **WHEN** a multi-batch result is executed and not read, and `memory_status()` is called
- **THEN** the table lists a `HOLDER` row of pool `CLIENT_RESULTS` for that result, and after the result is closed a new table lists none

#### Scenario: Closed database
- **WHEN** `memory_status()` is called after the database was closed
- **THEN** it raises `LBJ-python-database-closed`

### Requirement: Database catalog
`Database.catalog()` SHALL return the engine's catalog table as a `pyarrow.Table` with the columns `table`, `kind`, `property`, `type`, `support`, `primary_key`, and `index_mode`, one row per property of every node and relationship table. The table SHALL stay valid after the database is closed. A closed database SHALL raise `LBJ-python-database-closed`.

#### Scenario: Node table with its primary key
- **WHEN** `catalog()` is called on the committed benchmark fixture database
- **THEN** the table has rows of kind `NODE` for table `Person`, exactly one of them has `primary_key` true, and its `index_mode` is one of `NATIVE`, `REBUILT`, and `SCAN`

#### Scenario: Relationship tables
- **WHEN** `catalog()` is called on the committed benchmark fixture database
- **THEN** every relationship table of the fixture appears with kind `REL`

#### Scenario: Closed database
- **WHEN** `catalog()` is called after the database was closed
- **THEN** it raises `LBJ-python-database-closed`

### Requirement: Completions
`Database.completions(text, cursor)` SHALL return the engine's completion candidates for the word that ends at `cursor`, a code-point offset into `text` equal to a Python `str` index, as a `pyarrow.Table` with the columns `candidate`, `kind`, and `replace_start`. Malformed or incomplete text SHALL NOT raise. A `text` that is not a `str`, or a `cursor` that is not an `int` in `0..len(text)`, SHALL raise `LBJ-python-invalid-argument` before any Java call.

#### Scenario: Label after a colon
- **WHEN** `completions("MATCH (n:Per", 12)` is called on the committed benchmark fixture database
- **THEN** the table has a row with candidate `Person`, kind `LABEL`, and replace start 9

#### Scenario: Keyword
- **WHEN** `completions("MATCH (n) RET", 13)` is called
- **THEN** the table has a row with candidate `RETURN`, kind `KEYWORD`, and replace start 10

#### Scenario: Non-ASCII text before the cursor
- **WHEN** completions are requested for a text with a non-ASCII string literal before the word at the cursor
- **THEN** `text[replace_start:cursor]` is exactly the partial word

#### Scenario: Malformed text
- **WHEN** `completions("MATCH (n:)) WHERE", 17)` is called
- **THEN** it returns a table, possibly empty, and raises nothing

#### Scenario: Cursor outside the text
- **WHEN** `completions("RETURN", 7)` or `completions("RETURN", -1)` is called
- **THEN** it raises `LBJ-python-invalid-argument`

### Requirement: Explain
`Connection.explain(query, codegen=False)` SHALL prepare `query` without executing it and return its physical plan explanation as a `str`, or with `codegen=True` its code generation report, with the engine's lines joined by line breaks. A failure to prepare SHALL raise the same error that `execute` raises for that query. A closed connection SHALL raise `LBJ-python-connection-closed`.

#### Scenario: Physical plan
- **WHEN** `explain` is called for a supported query on a committed fixture database
- **THEN** it returns the engine's physical explanation of that query, no `CLIENT_RESULTS` holder remains, and no query result exists

#### Scenario: Code generation report
- **WHEN** `explain(query, codegen=True)` is called for a supported query
- **THEN** it returns the engine's code generation report of that query, different from the physical explanation

#### Scenario: Syntax error
- **WHEN** `explain` is called with a statement that has a syntax error
- **THEN** it raises `QueryError` with `LBJ-client-parser`

### Requirement: Query profile
`execute(query, profile=True)` SHALL keep the query's execution profile once its result is read to its end, and `QueryResult.get_profile()` SHALL then return it as a `pyarrow.Table` with the columns `pipeline`, `operator`, `operator_name`, `metric`, and `value`, also after the result closed. Without `profile=True`, or when the result was not read to its end, `get_profile()` SHALL raise `LBJ-python-profile-unavailable`.

#### Scenario: Profile after a whole read
- **WHEN** a supported query is executed with `profile=True` and read with `get_as_arrow()`
- **THEN** `get_profile()` has a `time_nanos` row and an `output_rows` row for every operator of the query and a `wall_nanos` row for every pipeline

#### Scenario: Profile after batch reads
- **WHEN** a multi-batch query is executed with `profile=True` and read with `read_next_batch()` until it returns `None`
- **THEN** `get_profile()` returns the profile, and its `output_rows` row of the result collector equals the number of rows read

#### Scenario: Profile not requested
- **WHEN** a query is executed without `profile=True`, read to its end, and `get_profile()` is called
- **THEN** it raises `LBJ-python-profile-unavailable`

#### Scenario: Result closed before its end
- **WHEN** a multi-batch query is executed with `profile=True`, one batch is read, and the result is closed
- **THEN** `get_profile()` raises `LBJ-python-profile-unavailable`

#### Scenario: Profile memory is released
- **WHEN** a profiled query is read to its end and the result and every table read from it are released
- **THEN** `CLIENT_RESULTS` current bytes return to their value before the query

### Requirement: Parameter value mapping
`execute` SHALL map each parameter value by its Python type: `None` to an untyped null, `bool` to `BOOL`, `int` to `INT64`, or to `INT128` when it is outside the `INT64` range, `float` to `DOUBLE`, `decimal.Decimal` to `DECIMAL` by the Java `BigDecimal` rule, `str` to `STRING`, `datetime.date` that is not a `datetime.datetime` to `DATE`, a naive `datetime.datetime` to `TIMESTAMP`, an aware `datetime.datetime` to `TIMESTAMP_TZ` at the same instant in UTC, and `datetime.timedelta` to `INTERVAL` with zero months and its days and remaining microseconds. A `list` or `tuple` SHALL map to a list parameter of its elements (`None`, `bool`, `int` in the `INT64` range, `float`, `str`, and nested lists or tuples), typed by the engine as native types a list parameter; elements whose types native cannot join SHALL fail with native's message. Other types, as values or list elements, SHALL fail with the parameter-type unsupported-feature error before anything is prepared. Keys MUST be `str`.

#### Scenario: Supported values round-trip
- **WHEN** `RETURN $b, $i, $s, $d, $n, $x` is executed with `True`, `-7`, `"Grüße"`, `date(2011, 1, 1)`, `None` and `-0.0`
- **THEN** the Arrow table has columns `$b`, `$i`, `$s`, `$d`, `$n` and `$x` holding those values as `bool`, `int64`, `large_utf8`, `date32`, a null and a `double` with the sign bit set

#### Scenario: Special floats round-trip
- **WHEN** `RETURN $a, $b` is executed with `float('nan')` and `float('inf')`
- **THEN** both columns are `double` and hold a NaN and +inf

#### Scenario: Exact numerics round-trip
- **WHEN** `RETURN $w, $d` is executed with `2**100` and `Decimal("-123.45")`
- **THEN** the columns are `decimal128(38, 0)` and `decimal128(5, 2)` and hold those exact values

#### Scenario: Timestamps round-trip
- **WHEN** `RETURN $t, $z` is executed with `datetime(1969, 12, 31, 23, 59, 59, 999999)` and `datetime(2020, 1, 1, 2, 0, tzinfo=timezone(timedelta(hours=2)))`
- **THEN** the columns are `timestamp[us]` and `timestamp[us, tz=UTC]`, holding -1 and the value of 2020-01-01 00:00:00 UTC

#### Scenario: Boolean is not an integer
- **WHEN** `True` is passed where an `INT64` comparison is needed
- **THEN** it is sent as `BOOL`, and binding fails with native's message for that comparison

#### Scenario: Integer out of range
- **WHEN** an `int` outside the `INT128` range is passed
- **THEN** `execute` raises a query error naming the parameter before anything is prepared

#### Scenario: Decimal out of range
- **WHEN** `Decimal("NaN")`, `Decimal("Infinity")` or a `Decimal` with 39 significant digits is passed
- **THEN** `execute` raises a query error naming the parameter before anything is prepared

#### Scenario: Unsupported value type
- **WHEN** a `datetime.time` or `dict` value, or a list holding a `datetime.time`, is passed
- **THEN** `execute` raises `UnsupportedFeatureError` with the parameter-type diagnostic naming the parameter and the Python type, and nothing is prepared

#### Scenario: Non-string key
- **WHEN** a mapping with a non-`str` key is passed
- **THEN** `execute` raises `TypeError` before anything is prepared

#### Scenario: One parameter set per execute
- **WHEN** `execute` with parameters succeeds or fails at any step
- **THEN** the session holds no parameter set afterwards

#### Scenario: Timedelta round-trips
- **WHEN** `execute("RETURN $p AS p", {"p": datetime.timedelta(days=-1, microseconds=5)})` is read
- **THEN** the result is the `INTERVAL` (0, -1, 5)

#### Scenario: List value
- **WHEN** `UNWIND $p AS x RETURN x` runs with `p` as `[1, None, 3]`, and `RETURN $p` with `[1, 2.5]`
- **THEN** the rows are 1, null and 3, and the list is `[1.0, 2.5]`

### Requirement: Polars refuses interval results
`get_as_pl` SHALL raise `UnsupportedFeatureError` with the code `LBJ-python-polars-interval`, naming the column, when a result column holds `INTERVAL` at any depth, because polars cannot import Arrow `month_day_nano`. The result SHALL stay unread.

#### Scenario: Interval column read through polars
- **WHEN** `get_as_pl` is called on a result with a top-level `INTERVAL` column or one nested in a list, struct or map
- **THEN** it raises that error without a polars panic, and `get_as_arrow` on the same result still returns its rows

### Requirement: Interval result values
`get_as_arrow` SHALL return an `INTERVAL` column as `month_day_nano_interval`. Python value accessors SHALL return each `INTERVAL`, also inside lists, structs, maps, unions, nodes, relationships and paths, as native `v0.22.1` value text.

#### Scenario: Arrow type
- **WHEN** `RETURN interval('1 month 1 day') AS i` is read with `get_as_arrow`
- **THEN** the column type is `month_day_nano_interval`, and the value has 1 month, 1 day and 0 nanoseconds

#### Scenario: Native text in Python values
- **WHEN** a query returning an `INTERVAL`, a list and a struct of intervals, and a null is read through the value accessors
- **THEN** the values are the native texts, such as `1 month 1 day`, with the null as `None`

#### Scenario: Export range error in Python
- **WHEN** a value beyond the export range is read
- **THEN** Python raises the error with the code `LBJ-main-arrow-export-interval-range`, and the live-export count returns to its baseline

### Requirement: Interval bridge stress
The bridge stress suite SHALL cover results with top-level and nested `INTERVAL` columns: random release order, release from foreign threads, GC-driven release, exit with live arrays, and cancellation. Each SHALL end with the live-export count at its baseline, except the exit case, which checks the child's exit.

#### Scenario: Interval stress runs
- **WHEN** the stress tests run with fixed seeds and bounded timeouts over a multi-batch interval result
- **THEN** no array is released twice or read after release, and the live-export count returns to baseline

### Requirement: Connection time zone
The Python `Connection` SHALL expose the session time zone for reading and setting, and SHALL raise the package's error type for an invalid zone.

#### Scenario: Setting the zone
- **WHEN** a Python connection sets its time zone to `America/New_York` and runs `RETURN current_timezone()`
- **THEN** the result is `America/New_York`

#### Scenario: Invalid zone from Python
- **WHEN** a Python connection sets its time zone to `Nope/Zone`
- **THEN** the package's error type is raised and the zone is unchanged
