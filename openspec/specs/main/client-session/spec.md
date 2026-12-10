# client-session Specification

## Purpose

The single foreign-facing facade of Ladybug4j. In-process clients such as the Python package and its TUI pass only primitives and strings in. They get back opaque handles, tables, and one stable exception type, so no other Java object, generic, or exception crosses the boundary.

## Requirements

### Requirement: Session open and ownership
A client session SHALL be opened either from a database path with engine options, in which case it owns the database it opens, or over an already open database, which it borrows. Closing a session SHALL close an owned database after the session's results, and SHALL leave a borrowed database open.

#### Scenario: Owned database closes with the session
- **WHEN** a session opened from a path is closed
- **THEN** its database is closed after every result of the session was closed

#### Scenario: Borrowed database stays open
- **WHEN** a session opened over an open database is closed
- **THEN** the database stays open and accepts new connections and sessions

#### Scenario: Open failure is a client error
- **WHEN** a session is opened from a path that has a pending WAL artifact or is not a supported database
- **THEN** opening fails with a client error carrying a stable code, and no session or database stays open

### Requirement: Opening a session with engine options
Opening a session from a path SHALL take, as primitive arguments:
- the database's memory budget in bytes;
- its worker count, where 0 means the engine default;
- its codegen mode name, one of `INTERPRETED`, `EAGER`, `TIERED`, `ADAPTIVE`, and `VERIFY`, where `VERIFY` is eager compilation with scalar verification;
- the names of the built-in opt-in optimizer rules to switch on;
- the spill directory, where an empty string means spilling is off;
- the spill quota in bytes, where 0 means no quota.

Every other engine option SHALL keep its default.

#### Scenario: Options are applied
- **WHEN** a session is opened with a budget of 256 MiB, 2 workers, and mode `INTERPRETED`
- **THEN** the database's memory status reports a budget of 268,435,456 bytes, its queries run with 2 workers, and no stage is compiled

#### Scenario: Default worker count
- **WHEN** a session is opened with a worker count of 0
- **THEN** its queries run with the engine's default worker count

#### Scenario: Verify mode
- **WHEN** a session is opened with mode `VERIFY`
- **THEN** its database compiles eagerly and verifies every compiled batch against the scalar evaluators

#### Scenario: Adaptive mode
- **WHEN** a session is opened with mode `ADAPTIVE`
- **THEN** its database runs in the engine's adaptive codegen mode

#### Scenario: Spill options are applied
- **WHEN** a session is opened with a writable spill directory and a quota of 1 GiB, and another with an empty spill directory
- **THEN** the first database's memory status reports that directory and a quota of 1,073,741,824 bytes, and the second reports spilling off

### Requirement: Open options are validated first
A budget below `Limits.MIN_MEMORY_BUDGET_BYTES`, a negative worker count, a mode name other than the five accepted names, an unknown opt-in rule name, a spill directory that names an existing regular file or cannot be created, or a negative spill quota SHALL fail with the invalid-argument client error before any database file is opened.

#### Scenario: Budget below the minimum
- **WHEN** a session is opened with a budget of `Limits.MIN_MEMORY_BUDGET_BYTES` minus one
- **THEN** opening fails with the invalid-argument client error stating the minimum, and no database file is opened

#### Scenario: Unknown mode
- **WHEN** a session is opened with mode `eager` in lower case, or `FAST`
- **THEN** opening fails with the invalid-argument client error listing the accepted names

#### Scenario: Invalid spill options
- **WHEN** a session is opened with a spill directory that names a regular file, or with a quota of -1
- **THEN** opening fails with the invalid-argument client error naming the option, and no database file is opened

### Requirement: Prepare returns a handle before execution
Preparing a query SHALL parse, bind, plan, optimize, map, and lower it on the caller's thread, and SHALL then return a new result handle in the prepared state. Nothing is executed until the handle is run. A query that fails to prepare SHALL return no handle and leave no table entry.

#### Scenario: Handle exists before execution
- **WHEN** a supported read query is prepared
- **THEN** a handle is returned, no operator has run, and no bytes are held in `CLIENT_RESULTS` for it

#### Scenario: Syntax error with span
- **WHEN** a query with a syntax error is prepared
- **THEN** preparation fails with a client error whose message is the native parser text and whose span locates the offending token in code points of the original query, and no handle is created

### Requirement: Run executes on the caller's thread
Running a prepared handle SHALL execute every pipeline the root pipeline depends on, on the calling thread, start the root pipeline, and return once the first result batch is ready, the stream has ended, or the execution failed, bounded by the database's query timeout. The handle is then streaming. A handle SHALL be run at most once; running it again, or concurrently from a second thread, SHALL fail with an invalid-state client error and leave the first run unaffected.

#### Scenario: Successful run holds the result
- **WHEN** a prepared handle is run and the query starts producing
- **THEN** the handle is in the streaming state, its first batch is ready, and the batches it holds are in `CLIENT_RESULTS` under the result's holder until taken or released

#### Scenario: Second run is rejected
- **WHEN** a handle that already ran, or that is running on another thread, is run
- **THEN** the call fails with the invalid-state client error and the earlier run's state and result are unchanged

#### Scenario: Execution failure keeps the handle
- **WHEN** a run fails before its first batch is ready
- **THEN** the run fails with a client error carrying the execution's stable diagnostic, the handle is in the failed state, holds no result bytes, and still needs to be closed

### Requirement: Cancellation from any thread
Cancelling a handle SHALL be callable from any thread and SHALL NOT wait for the execution to stop. Cancelling a prepared handle SHALL make its later run fail with the cancellation diagnostic. Cancelling a running handle SHALL stop the execution, including one that has not yet started its operators. Cancelling a streaming or exported handle whose stream has not ended SHALL stop its stream as specified for exported streams. Cancelling a handle whose stream ended, or a failed or cancelled handle, SHALL do nothing.

#### Scenario: Cancel during a run
- **WHEN** one thread runs a handle and another thread cancels it while it runs
- **THEN** the run fails with the cancellation diagnostic within the join timeout, no result bytes are held, and the cancel call returned without waiting for the run

#### Scenario: Cancel before run
- **WHEN** a prepared handle is cancelled and then run
- **THEN** the run fails with the cancellation diagnostic and no operator runs

#### Scenario: Cancel races the start of a run
- **WHEN** cancel and run of the same prepared handle are started concurrently many times
- **THEN** every run either fails with the cancellation diagnostic or completed before the cancel took effect, and no run continues after a cancel that it observed has returned

#### Scenario: Cancel after completion
- **WHEN** an exported handle whose stream was read to its end is cancelled
- **THEN** the call does nothing and the arrays already handed out stay readable

### Requirement: Handles are validated
A handle SHALL be an opaque non-zero `long` that is never reused within the process. Every call taking a handle SHALL check it against the session's table, and SHALL fail with a distinct stable client error for a handle that was never issued, one issued by another session, and one already closed. An invalid handle MUST NOT reach any other session's state or any native memory.

#### Scenario: Closed handle
- **WHEN** any handle-taking call is made with a handle after it was closed
- **THEN** the call fails with the stale-handle client error

#### Scenario: Foreign handle
- **WHEN** a handle issued by one session, or any value whose session part names another session issued in the process, is passed to another session, including a session over the same database
- **THEN** the call fails with the foreign-handle client error without consulting the other session's table, and neither session's state changes

#### Scenario: Never-issued handle
- **WHEN** zero, a negative value, a value whose session part was never issued in the process, or a value of the receiving session that it never issued is passed as a handle
- **THEN** the call fails with the invalid-handle client error

### Requirement: Closing a result
Closing a handle SHALL cancel it if it is running or streaming and not exported, wait for the execution to stop within the join timeout, release its untaken batches exactly once, and remove it from the table. A close that times out SHALL fail with the client timeout diagnostic, and the execution SHALL then release its state itself when it ends. Closing an exported handle SHALL remove it from the table without stopping its stream, which keeps yielding batches until it ends or is released.

#### Scenario: Close releases client results
- **WHEN** a streaming handle that was never exported is closed
- **THEN** its holder disappears from the memory status and `CLIENT_RESULTS` current bytes return to their value before the run

#### Scenario: Close while running
- **WHEN** a handle is closed by one thread while another thread runs it
- **THEN** the run fails with the cancellation diagnostic, the close returns after it stopped, and no result bytes remain held

#### Scenario: Close an exported handle
- **WHEN** an exported handle is closed while the consumer still holds its stream
- **THEN** later calls with the handle fail with the stale-handle client error, the stream still yields every remaining batch, and the result's bytes are returned only when the stream and its batches are released

### Requirement: Closing a session
Closing a session SHALL be idempotent, reject every later call with the session-closed client error, cancel every running handle and every stream of its handles that has not ended, including exported streams, wait for them to stop within the join timeout, and close every handle. Arrays already handed out by exported streams SHALL stay valid until released.

#### Scenario: Close with open results
- **WHEN** a session with prepared, running, and streaming handles is closed
- **THEN** the running handle's run fails with the cancellation diagnostic, every handle is closed, and the session's `CLIENT_RESULTS` holders are gone

#### Scenario: Calls after close
- **WHEN** any session method is called after the session closed
- **THEN** it fails with the session-closed client error

#### Scenario: Prepare races close
- **WHEN** prepare and session close run concurrently
- **THEN** prepare either fails with the session-closed client error or returns a handle that the close then closed; no handle outlives the closed session

#### Scenario: Exported result outlives its session
- **WHEN** a session that owns its database is closed while a consumer holds an exported stream of one of its handles and one imported batch
- **THEN** the close succeeds without a leak report, the imported batch stays readable, the next `get_next` fails with an error naming the cancellation diagnostic, and releasing the stream and the batch returns the result's bytes

### Requirement: Only client errors cross the boundary
Every failure of a session method SHALL be thrown as the single client exception type. It SHALL carry a stable code, a message, and a source span as code-point start and end offsets on the original query, or `-1` for both when the failure has no position. Parser and binder failures SHALL keep their native message text and span. Unsupported features and execution failures SHALL use their existing stable diagnostic as the code. A JVM `VirtualMachineError` SHALL propagate unchanged.

#### Scenario: Binder error
- **WHEN** a query that native rejects during binding is prepared
- **THEN** the client error's code is the client binder code, its message is the exact native text, and its span is the binder's span

#### Scenario: Unsupported feature
- **WHEN** a query using an unsupported clause or operator is prepared
- **THEN** the client error's code is that feature's stable diagnostic identifier

#### Scenario: Internal failure
- **WHEN** a session method fails with an unexpected runtime exception
- **THEN** the caller receives a client error with the internal code, a message naming the original exception type, and no other Java exception type

### Requirement: Session tables
The catalog, completion, explain, profile, and memory-status methods SHALL export their tables through the Arrow export path into a consumer-allocated stream, with named, typed columns (`STRING` as `large_utf8`, `INT64` as `int64`, or `BOOL` as `bool`), where `STRING` cells may be null. Each method's column names, types, and row order SHALL be fixed and deterministic for the same database state. Table bytes SHALL be held in `CLIENT_RESULTS` until the stream and its batches are released.

#### Scenario: Deterministic catalog table
- **WHEN** the catalog table is exported twice on the same database
- **THEN** both imported tables have identical columns and rows in the same order

#### Scenario: Table bytes released with the stream
- **WHEN** a session table is exported, imported, and every array and the stream are released
- **THEN** `CLIENT_RESULTS` current bytes return to their value before the export

#### Scenario: Table export with zero address
- **WHEN** a session table method is called with stream address zero
- **THEN** the call fails with the invalid-argument client error and nothing is allocated

### Requirement: Catalog table
The catalog table SHALL list one row per property of every node table and relationship table, with the table name, the table kind, the property name, its logical type name, its support level, whether it is the primary key, and the access mode (`NATIVE`, `REBUILT`, or `SCAN`) of an index on that property, or null when it has none.

#### Scenario: Node table with primary key
- **WHEN** the catalog table is requested for a database with a node table that has a primary-key index
- **THEN** that table's primary-key row has kind `NODE`, primary key true, and the index's current access mode

### Requirement: Completions
Completions for a text and a code-point cursor SHALL return candidates for the word that ends at the cursor: the Cypher keywords the grammar accepts there, and catalog table, relationship, and property names where it accepts an identifier. Each candidate SHALL carry its kind and the code-point offset where the replaced word starts, match the partial word case-insensitively, and be ordered by kind, then name.

#### Scenario: Keyword after a pattern
- **WHEN** completions are requested for `MATCH (n) RET` with the cursor at the end
- **THEN** the candidates include keyword `RETURN` with replace start 10

#### Scenario: Label after a colon
- **WHEN** completions are requested for `MATCH (n:Per` with the cursor at the end on a database with a node table `Person`
- **THEN** the candidates include label `Person` with replace start 9

### Requirement: Completion input validation
Completions MUST NOT fail on malformed or incomplete query text. A cursor outside the text SHALL fail with the invalid-argument client error.

#### Scenario: Malformed text
- **WHEN** completions are requested for `MATCH (n:)) WHERE` with the cursor at the end
- **THEN** the call returns a table, possibly empty, and does not fail

#### Scenario: Invalid cursor
- **WHEN** the cursor is negative or beyond the text's code-point length
- **THEN** the call fails with the invalid-argument client error

### Requirement: Explain
Explaining a query SHALL prepare it without executing it and return its explanation as one row per line. Mode `0` SHALL return the physical plan explanation and mode `1` the code generation report. Any other mode SHALL fail with the invalid-argument client error. Preparation failures SHALL be reported as for prepare.

#### Scenario: Physical explain
- **WHEN** a supported query is explained with mode `0`
- **THEN** the rows are the lines of the prepared statement's physical explanation, and no operator runs and no result bytes are held

#### Scenario: Unknown mode
- **WHEN** a query is explained with mode `2`
- **THEN** the call fails with the invalid-argument client error

### Requirement: Profile
The profile of a handle whose stream ended SHALL list its execution profile as one row per pipeline, operator, and metric, with the metric's value, also after the handle was exported and its stream released. Requesting the profile of a handle whose stream has not ended, or that failed or was cancelled, SHALL fail with the invalid-state client error.

#### Scenario: Profile after success
- **WHEN** the profile of a handle whose stream was read to its end is requested
- **THEN** it contains a row for every operator of the physical plan with that operator's row metric

#### Scenario: Profile after export and release
- **WHEN** a handle is exported, its stream is read to its end and released, and its profile is then requested
- **THEN** the profile is returned and equals the one requested before the release

#### Scenario: Profile before run
- **WHEN** the profile of a prepared handle, or of a streaming handle whose stream has not ended, is requested
- **THEN** the call fails with the invalid-state client error

### Requirement: Memory status table
The memory-status table SHALL list the database budget, the per-query limit, each pool's counters, each current holder with its pool and bytes, the spill directory with the spill quota and the spill bytes on disk, and each running query's spillable, pinned, working and spilled bytes, and SHALL never block reservations or releases. A client result's holder SHALL report the chunk bytes of its result-stream region.

#### Scenario: Result holder listed
- **WHEN** the memory status is requested while a streaming handle holds untaken batches
- **THEN** it contains that result's holder in `CLIENT_RESULTS` with its region's chunk bytes, at least those batches' bytes

#### Scenario: Spill rows
- **WHEN** the memory status is requested on a database without a spill directory, and on one with a spill directory and a 1 GiB quota while a query runs
- **THEN** the first lists one `SPILL` row set named `off` with zero quota and bytes, and the second lists the directory with quota 1,073,741,824 and a `QUERY` row set for the running query

### Requirement: Exporting a result handle
Exporting a streaming handle SHALL fill the given stream with the handle's result stream as specified by the Arrow export capability, and move the handle to the exported state. A handle SHALL be exported at most once. Exporting a handle that is not streaming, or that was already exported, SHALL fail with the invalid-state client error without touching the address.

#### Scenario: Export a succeeded handle
- **WHEN** a streaming handle is exported to a consumer-allocated stream
- **THEN** the stream yields the handle's rows, and the handle is in the exported state

#### Scenario: Export before success
- **WHEN** a prepared, running, failed, or cancelled handle is exported
- **THEN** the call fails with the invalid-state client error and the address is untouched

#### Scenario: Second export
- **WHEN** an exported handle is exported again
- **THEN** the call fails with the invalid-state client error, and the first stream is unaffected

### Requirement: Cancelling an exported stream
Cancelling an exported handle whose stream has not ended SHALL cancel its query, SHALL make every later batch request on its stream fail with an error naming the cancellation diagnostic, SHALL end a batch request that is waiting within the join timeout, SHALL NOT wait for the consumer, and SHALL leave batches already handed out valid until released.

#### Scenario: Cancel between batches
- **WHEN** a consumer has read one batch of a multi-batch export and the handle is cancelled from another thread
- **THEN** the next batch request fails with an error naming the cancellation diagnostic, the batch already read stays readable, and releasing it and the stream returns the result's bytes

#### Scenario: Cancel during a waiting batch request
- **WHEN** a consumer thread waits in a batch request and the handle is cancelled from another thread
- **THEN** the request fails with an error naming the cancellation diagnostic within the join timeout

### Requirement: Live-export count for shutdown
The session facade SHALL expose the process-wide count of live exported streams and arrays as a static call that needs no session, never blocks, and never fails. A launcher SHALL be able to refuse JVM shutdown while the count is non-zero.

#### Scenario: Count readable after every session closed
- **WHEN** a result is exported, its session and database are closed, and the stream is still held
- **THEN** the count is non-zero, and it returns to zero once the stream and its arrays are released

### Requirement: Required JVM options are published
The required JVM options SHALL be listed in one Java-side source, as one command-line argument per entry, and SHALL be readable from the distributable jar as a resource before any JVM starts. The launcher's options printout, the startup validator, and the jar manifest SHALL agree with that source.

#### Scenario: Resource lists the options
- **WHEN** the required-options resource is read from the built jar without starting a JVM
- **THEN** it lists the vector module, native access, and `java.nio` opening options, each as one argument

#### Scenario: Sources agree
- **WHEN** the startup validator's checked options, the launcher's printout, and the jar manifest's entries are compared with the resource
- **THEN** each names exactly the resource's options

### Requirement: Client limits are published
The minimum memory budget and the default budget's percentage of physical memory SHALL be readable from the distributable jar as a resource before any JVM starts, and SHALL equal `Limits.MIN_MEMORY_BUDGET_BYTES` and `Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL`.

#### Scenario: Resource matches the contract
- **WHEN** the client-limits resource is read from the built jar and compared with `Limits`
- **THEN** it states a minimum budget of 67,108,864 bytes and a default of 80 percent, each equal to its constant

### Requirement: Arrow JNI extraction failures are named
When the Arrow C Data JNI library cannot be extracted or loaded, for example because the extraction directory is missing or not writable, the first export SHALL fail with a stable client error naming the directory, before the stream struct is touched.

#### Scenario: Unwritable extraction directory
- **WHEN** an export is attempted in a JVM whose extraction directory is not writable and the library is not yet loaded
- **THEN** the export fails with the stable JNI-load client error naming that directory, and the stream address is untouched

### Requirement: Exported handles drop their execution
Once an exported handle's stream has ended, failed, or been released, the handle SHALL hold neither its connection nor its prepared plan. It SHALL keep only its state and, after a complete stream, its profile table.

#### Scenario: Connection released at stream end
- **WHEN** an exported handle's stream is read to its end
- **THEN** the handle's connection is closed and its plan is no longer referenced, while the handle stays open until closed

### Requirement: Embedded initialization
The session facade SHALL offer one static initialization call for an embedding launcher, taking a log directory and a log level. It SHALL run the engine's startup validation, route engine logging to the log directory, route Java's standard output and standard error to that directory, and return the build version. Repeating it with equal arguments SHALL do nothing; different arguments SHALL fail with the invalid-state client error.

#### Scenario: Initialization configures logging
- **WHEN** an embedding JVM calls the initialization with a writable directory and level `INFO`
- **THEN** it returns the build version, an engine log file exists in that directory, and a record logged at `INFO` by engine code is written to it

#### Scenario: Standard streams are redirected
- **WHEN** engine or library code writes to `System.out` or `System.err` after initialization
- **THEN** the text is written to a file in the log directory and not to the process's standard streams

#### Scenario: Validation failure
- **WHEN** the initialization runs in a JVM that lacks a required JVM option
- **THEN** it fails with a client error whose code is the startup diagnostic and whose message names every missing option, and logging is unchanged

#### Scenario: Repeated initialization
- **WHEN** the initialization is called a second time with a different level or directory
- **THEN** it fails with the invalid-state client error and the first configuration stays in effect

#### Scenario: Unusable log directory
- **WHEN** the log directory cannot be created or written
- **THEN** the initialization fails with the invalid-argument client error naming the directory

### Requirement: Log levels for embedding
The initialization SHALL accept exactly the levels `DEBUG`, `INFO`, `WARNING`, `ERROR`, and `OFF`, and apply each to every engine logger and to the logging of bundled libraries. Any other level SHALL fail with the invalid-argument client error.

#### Scenario: Library logging follows the level
- **WHEN** the initialization is called with level `WARNING` and a bundled library logs a warning through its logging API
- **THEN** the warning appears in the engine log file, and nothing is written to standard error

#### Scenario: Unknown level
- **WHEN** the initialization is called with level `TRACE`
- **THEN** it fails with the invalid-argument client error

### Requirement: Internal failures are logged
When a session method maps an unexpected throwable to the internal client error, it SHALL log that throwable with its stack trace and causes at error level before throwing, and the client error's message SHALL stay free of stack traces.

#### Scenario: Internal failure stack trace
- **WHEN** a session method fails with an unexpected runtime exception after embedded initialization
- **THEN** the caller receives the internal client error without a stack trace in its message, and the engine log contains the exception's type, message, and stack trace

### Requirement: Parameter sets
A session SHALL create parameter sets as handles validated like result handles. Typed setters SHALL store a value under a non-empty name: untyped null, `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `INT128` as its two 64-bit words, `DECIMAL(p, s)` as the two words of its scaled integer with its precision and scale, `DOUBLE`, `FLOAT`, `DATE` as days since the epoch, each timestamp type as its type name and its count since the epoch in the type's unit, `INTERVAL` as its months, days and microseconds, or `STRING`. A narrow or unsigned setter SHALL reject a value outside its type's range with the invalid-argument client error; the `UINT64` setter SHALL take the value's 64 bits. The decimal setter SHALL reject an invalid precision or scale, or a scaled integer whose magnitude reaches `10^p`. The timestamp setter SHALL reject a name that is not a timestamp type. The `DOUBLE` and `FLOAT` setters SHALL take a Java `double` and `float` and keep every value, NaN and infinities included, bit for bit. Setting a name again replaces its value. Prepare SHALL take a parameter set handle, or zero for none, and SHALL consume a non-zero set whether preparation succeeds or fails.

#### Scenario: Prepare with a parameter set
- **WHEN** a set holds `id` as an `INT64`, and `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with it and run
- **THEN** the result holds the rows for the supplied value, and the set handle is stale afterwards

#### Scenario: Integer-width setters
- **WHEN** a set holds `a` as `INT8` -5, `b` as `UINT16` 65535 and `c` as `UINT64` with all bits set, and `RETURN $a, $b, $c` is prepared with it and run
- **THEN** the columns are typed `INT8`, `UINT16` and `UINT64` and hold -5, 65535 and 18446744073709551615

#### Scenario: Floating setters
- **WHEN** a set holds `d` as `DOUBLE` -0.0, `n` as `DOUBLE` NaN and `f` as `FLOAT` 0.1, and `RETURN $d, $n, $f` is prepared with it and run
- **THEN** the columns are typed `DOUBLE`, `DOUBLE` and `FLOAT` and hold those exact bit patterns

#### Scenario: Exact numeric setters
- **WHEN** a set holds `b` as `INT128` `-2^127` and `d` as `DECIMAL(5, 2)` -123.45, and `RETURN $b, $d` is prepared with it and run
- **THEN** the columns are typed `INT128` and `DECIMAL(5, 2)` and hold those exact values

#### Scenario: Timestamp setters
- **WHEN** a set holds `t` as `TIMESTAMP` -1, `n` as `TIMESTAMP_NS` `Long.MAX_VALUE` and `z` as `TIMESTAMP_TZ` 0, and `RETURN $t, $n, $z` is prepared with it and run
- **THEN** the columns are typed `TIMESTAMP`, `TIMESTAMP_NS` and `TIMESTAMP_TZ` and hold those exact values

#### Scenario: Failed prepare consumes the set
- **WHEN** a query with a syntax error is prepared with a parameter set
- **THEN** preparation fails with the native parser error, no result handle is created, and the set handle is stale

#### Scenario: Zero means no parameters
- **WHEN** a query without parameters is prepared with zero
- **THEN** preparation succeeds as before, and a query with a parameter fails with the missing-parameter binder error

#### Scenario: Invalid setter arguments
- **WHEN** a setter is called with an empty or null name, a string value that is not valid UTF-16, a narrow or unsigned value outside its type's range, a decimal with precision 39, scale above its precision, or scaled integer 10^5 at precision 5, or a timestamp whose type name is `DATE` or `TIMESTAMPTZ`
- **THEN** the call fails with the invalid-argument client error and the set is unchanged

#### Scenario: Wrong handle kind
- **WHEN** a result handle is passed where a parameter set is expected, or a parameter set where a result handle is expected
- **THEN** the call fails with the invalid-handle client error and neither handle changes

#### Scenario: Interval setter
- **WHEN** an interval parameter (1, -2, 3) is set, including values with each field at an extreme, and a statement returning it is prepared
- **THEN** the result holds exactly those fields

### Requirement: Closing a parameter set
Closing a parameter set that no prepare consumed SHALL remove it from the table. Closing the session SHALL drop every open set.

#### Scenario: Close an unused set
- **WHEN** a parameter set is created, filled and closed without a prepare
- **THEN** later calls with its handle fail with the stale-handle client error

### Requirement: Java connection parameters
`Connection` SHALL prepare, execute and query with an immutable typed parameter-value object that maps names to untyped null, `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `INT128` from a `BigInteger`, `DECIMAL` from a `BigDecimal`, `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP`, `TIMESTAMP_SEC`, `TIMESTAMP_MS` and `TIMESTAMP_NS` from a `LocalDateTime`, `TIMESTAMP_TZ` from an `Instant`, `INTERVAL` from its months, days and microseconds, or `STRING` values. A `BigDecimal` SHALL take scale `max(scale, 0)` and precision `max(digits, scale, 1)`, where `digits` counts the digits of its scaled integer at that scale, and SHALL be rejected above precision 38; a `BigInteger` outside the `INT128` range SHALL be rejected. A timestamp value SHALL be rejected when it has non-zero digits below its type's unit or its count since the epoch leaves the `INT64` range. Values given at prepare SHALL bind the statement and be its defaults. Values given at execute SHALL override the defaults for that execution only.

#### Scenario: One statement, many values
- **WHEN** `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with `id` = 1 and executed with `id` = 1, 2 and 3
- **THEN** each execution returns the row for its own value, and all executions use the plan built at prepare

#### Scenario: Prepare-time values are defaults
- **WHEN** a statement prepared with `id` = 1 is executed without values after an execution with `id` = 2
- **THEN** it returns the row for `id` = 1

#### Scenario: Prepare without values
- **WHEN** a statement with a parameter is prepared without a value for it and executed with one
- **THEN** preparation succeeds without a plan, the execution binds and plans for the supplied value, and explaining the statement before then fails with the missing-parameter binder error

#### Scenario: Width change plans again
- **WHEN** a statement is executed with `id` as an `INT64` and then as an `INT8`
- **THEN** the second execution plans again, because the parameter signature differs, and both return native's rows

#### Scenario: Floating type change plans again
- **WHEN** `MATCH (a:Person) WHERE a.ID = $x RETURN a.ID` is executed with `x` as an `INT64` and then as a `DOUBLE`
- **THEN** the second execution plans again over the `DOUBLE` comparison, and both return native's rows

#### Scenario: Decimal parameter types
- **WHEN** `RETURN $d` is executed with `d` as `new BigDecimal("12.340")`, `new BigDecimal("1E+3")` and `new BigDecimal("0.05")`
- **THEN** the column types are `DECIMAL(5, 3)`, `DECIMAL(4, 0)` and `DECIMAL(2, 2)`, each holding the exact value, and a change of precision or scale plans again

#### Scenario: Timestamp parameter types
- **WHEN** `RETURN $t` is executed with `t` as a `TIMESTAMP` `LocalDateTime` of 1969-12-31T23:59:59.999999, as a `TIMESTAMP_MS` `LocalDateTime` of 2020-01-01T00:00:00.123, and as an `Instant` of 1970-01-01T00:00:00Z
- **THEN** the column types are `TIMESTAMP`, `TIMESTAMP_MS` and `TIMESTAMP_TZ`, holding -1, 1577836800123 and 0, and each change of type plans again

#### Scenario: Timestamp precision is not rounded
- **WHEN** a `TIMESTAMP` value with 1 nanosecond, or a `TIMESTAMP_SEC` value with 1 millisecond, is given
- **THEN** it is rejected with the invalid-parameter error naming the parameter, before anything is prepared

#### Scenario: Interval parameter type
- **WHEN** a statement prepared with an `INTERVAL` value is executed with another `INTERVAL` value
- **THEN** the second execution uses the new value, with no change of the bound type

### Requirement: Plans follow parameter types
A prepared statement SHALL reuse its plan for every execution whose parameter types equal those it was planned for. An execution with other types SHALL bind and plan again, with the same errors a fresh prepare would raise, and the statement SHALL keep the newest plan. A statement with a parameter `SKIP` or `LIMIT` SHALL bind and plan for every execution.

#### Scenario: Type change plans again
- **WHEN** `RETURN $x` prepared with an `INT64` `x` is executed with a `STRING` `x`
- **THEN** the execution plans again and returns a `STRING` column, and the next `STRING` execution reuses that plan

#### Scenario: Type change that cannot bind
- **WHEN** a statement prepared with `id` as an `INT64` in `p.ID = $id` is executed with a `BOOL` `id`
- **THEN** the execution fails with native's binder message, and the statement still runs with `INT64` values

#### Scenario: Parameter limit plans per execution
- **WHEN** a statement with `LIMIT $n` runs with `n` = 2 and then `n` = 5
- **THEN** the executions return 2 and 5 rows, each from its own plan

#### Scenario: Reuse does no planning
- **WHEN** a prepared statement runs again with values of the same types
- **THEN** no binding, planning, optimization or mapping happens for that execution

### Requirement: Profiled run
A prepared handle SHALL run with or without its profile requested. A profiled run SHALL record every operator's time for the handle's profile; an unprofiled run SHALL report zero operator times and every other metric as before. The Python `execute(query, profile=True)` and the TUI SHALL run profiled.

#### Scenario: Python profile has operator times
- **WHEN** a query is executed with `profile=True` and read to its end
- **THEN** its profile's `time_nanos` row is positive for every operator that produced a batch

### Requirement: Session time zone
A connection SHALL have a session time zone, UTC by default, that a caller can read and set. A zone SHALL be a region ID or an offset that Spark 4.0.1 accepts, and an invalid zone MUST fail without changing the current one. A statement SHALL use the zone in effect when it is executed, re-binding if the zone changed after it was prepared.

#### Scenario: Default zone
- **WHEN** a new connection runs `RETURN current_timezone()`
- **THEN** the result is `UTC`

#### Scenario: Invalid zone
- **WHEN** the session zone is set to `Nope/Zone`
- **THEN** the call fails with a clear error and the zone stays as it was

#### Scenario: Prepared statement after a zone change
- **WHEN** a statement extracting `hour` from a `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` is prepared at UTC, and executed after the zone is set to `Asia/Kolkata`
- **THEN** the result is 17

### Requirement: List parameter setter
A session SHALL set a list parameter from primitives only: the list as nodes in pre-order, with per node a kind (null, `BOOL`, `INT64`, `DOUBLE`, `STRING` or list), a list node's element count, the integer or floating value, and the node's running end in one UTF-8 byte array holding the strings. The element type SHALL follow native's typing of a list parameter, as the requirement "Parameter binding" states. A null array, a malformed encoding, invalid UTF-8, or elements native cannot join SHALL fail with the invalid-argument client error, the latter with native's message `Runtime exception: Cannot convert Python object to Lbug value : <type>  is incompatible with <type>`, and leave the set unchanged. The list SHALL be held as primitive arrays per nesting level, so its heap objects do not grow with its length.

#### Scenario: Typed list
- **WHEN** a set holds `p` as the nodes of `[1, null, "é"]` and `UNWIND $p AS x RETURN x` is prepared with it and run
- **THEN** the rows are the strings `1`, null and `é`

#### Scenario: Mixed list
- **WHEN** the nodes of `[1, true]` are set
- **THEN** the setter fails with the invalid-argument error and native's incompatible-types message, and the set is unchanged
