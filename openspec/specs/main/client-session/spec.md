# client-session Specification

## Purpose

The single foreign-facing facade of Ladybug4j. In-process clients such as the Python package and its TUI pass only primitives and strings in. They get back opaque handles, tables, and one stable exception type, so no other Java object, generic, or exception crosses the boundary.

## Requirements

### Requirement: Session open and ownership
A client session SHALL be opened either from a database path with engine options, in which case it owns the database it opens, or over an already open database, which it borrows. Closing a session SHALL close an owned database after the session's results, and SHALL leave a borrowed database open.

#### Scenario: Owned and borrowed databases
- **WHEN** a session opened from a path, and a session opened over an open database, are closed
- **THEN** the first database is closed after every result of the session was closed, and the second stays open and accepts new connections and sessions

#### Scenario: Open failure is a client error
- **WHEN** a session is opened from a path that has a pending WAL artifact or is not a supported database
- **THEN** opening fails with `LBJ-client-open`, and no session or database stays open

### Requirement: Opening a session with engine options
Opening a session from a path SHALL take exactly these primitive arguments, the current session-exposed options: memory budget in bytes; worker count, 0 meaning the engine default; codegen mode name, one of `INTERPRETED` and `ADAPTIVE`; names of built-in optimizer rules to switch on; names of built-in optimizer rules to switch off, empty keeping the rules on by default; work directory, empty meaning none (spilling off), with stage profiles off either way; spill quota in bytes, 0 meaning none; whether the database shares the process budget. Every other engine option SHALL keep its default. The process budget is one shared budget ("Shared process budget" of common/memory) per JVM for the sessions opened with sharing: the first such open sizes it at its memory budget, and a later sharing open with another memory budget SHALL fail with `LBJ-client-invalid-argument` before any file is opened.

#### Scenario: Options are applied
- **WHEN** a session is opened with a budget of 256 MiB, 2 workers, and mode `INTERPRETED`, and another with a worker count of 0
- **THEN** the first database's memory status reports a budget of 268,435,456 bytes, its queries run with 2 workers, and no stage is compiled; the second's queries run with the engine's default worker count

#### Scenario: Codegen modes
- **WHEN** sessions are opened with mode `ADAPTIVE`, and with the modes `EAGER`, `TIERED` and `VERIFY`
- **THEN** the first database runs in the engine's adaptive codegen mode, and the others fail with `LBJ-client-invalid-argument` naming `INTERPRETED, ADAPTIVE`

#### Scenario: Spill options are applied
- **WHEN** a session is opened with a work directory that does not exist yet and a quota of 1 GiB, and another with an empty work directory
- **THEN** the first database's memory status reports the work directory's `spill` subdirectory, which exists, and a quota of 1,073,741,824 bytes, and the second reports spilling off

#### Scenario: Sessions share the process budget
- **WHEN** two sessions are opened with sharing and a budget of 512 MiB, a third with sharing and 256 MiB, and a fourth without sharing
- **THEN** the first two report a shared budget of 536,870,912 bytes with both as members, the third fails with `LBJ-client-invalid-argument` naming the process budget's size, and the fourth reports no shared budget

### Requirement: Open options are validated first
A budget below `Limits.MIN_MEMORY_BUDGET_BYTES`, a negative worker count, a mode name other than the five accepted names, an unknown or repeated rule name in either list, a rule both switched on and off, a work directory that names an existing regular file or cannot be created, or a negative spill quota SHALL fail with `LBJ-client-invalid-argument` before any database file is opened.

#### Scenario: Invalid open options
- **WHEN** a session is opened with a budget of `Limits.MIN_MEMORY_BUDGET_BYTES` minus one, with mode `eager` in lower case or `FAST`, with a work directory that names a regular file, or with a quota of -1
- **THEN** opening fails with `LBJ-client-invalid-argument`, its message stating the minimum, listing the accepted names, or naming the option, and no database file is opened

### Requirement: Prepare returns a handle before execution
Preparing a query SHALL parse, bind, plan, optimize, map, and lower it on the caller's thread, and SHALL then return a new result handle in the prepared state. Nothing is executed until the handle is run. A query that fails to prepare SHALL return no handle and leave no table entry.

#### Scenario: Handle exists before execution
- **WHEN** a supported read query is prepared
- **THEN** a handle is returned, no operator has run, and no bytes are held in `CLIENT_RESULTS` for it

#### Scenario: Syntax error with span
- **WHEN** a query with a syntax error is prepared
- **THEN** preparation fails with `LBJ-client-parser`, a span locating the offending token in code points of the original query, and no handle is created

### Requirement: Run executes on the caller's thread
Running a prepared handle SHALL execute every pipeline the root pipeline depends on, on the calling thread, start the root pipeline, and return once the first result batch is ready, the stream has ended, or the execution failed, bounded by the database's query timeout. The handle is then streaming. A handle SHALL be run at most once; running it again, or concurrently from a second thread, SHALL fail with an invalid-state client error and leave the first run unaffected.

#### Scenario: Successful run holds the result
- **WHEN** a prepared handle is run and the query starts producing
- **THEN** the handle is in the streaming state, its first batch is ready, and the batches it holds are in `CLIENT_RESULTS` under the result's holder until taken or released

#### Scenario: Second run is rejected
- **WHEN** a handle that already ran, or that is running on another thread, is run
- **THEN** the call fails with `LBJ-client-invalid-state` and the earlier run's state and result are unchanged

#### Scenario: Execution failure keeps the handle
- **WHEN** a run fails before its first batch is ready
- **THEN** the run fails with a client error carrying the execution's stable diagnostic, the handle is in the failed state, holds no result bytes, and still needs to be closed

### Requirement: Cancellation from any thread
Cancelling a handle SHALL be callable from any thread and SHALL NOT wait for the execution to stop. Cancelling a prepared handle SHALL make its later run fail with the cancellation diagnostic; cancelling a running handle SHALL stop the execution, even before its operators start. A streaming or exported handle whose stream was not read to its end SHALL be cancelled as main/arrow-export "Exported stream cancellation and close" specifies, also when its production already ended. Cancelling a handle whose stream was read to its end, and a failed or cancelled handle, SHALL do nothing.

#### Scenario: Cancel during or before a run
- **WHEN** one thread runs a handle and another cancels it while it runs, and a prepared handle is cancelled and then run
- **THEN** each run fails with the cancellation diagnostic (the first within the join timeout, the second with no operator run), no result bytes are held, and the cancel call returned without waiting

#### Scenario: Cancel races the start of a run
- **WHEN** cancel and run of the same prepared handle are started concurrently many times
- **THEN** every run either fails with the cancellation diagnostic or completed before the cancel took effect, and no run continues after a cancel that it observed has returned

#### Scenario: Cancel an exported handle
- **WHEN** a consumer has read one batch of a multi-batch export and the handle is cancelled from another thread, and an exported handle whose stream was read to its end is cancelled
- **THEN** the first stream's next batch request fails with an error naming the cancellation diagnostic while the read batch stays readable; the second cancel does nothing and its arrays stay readable

#### Scenario: Cancel after production ended
- **WHEN** an exported handle's production has ended (its profile is readable) before the consumer read any batch, and the handle is cancelled
- **THEN** the consumer's next batch request fails with an error naming the cancellation diagnostic

### Requirement: Handles are validated
A handle SHALL be an opaque non-zero `long` that is never reused within the process. Every call taking a handle SHALL check it against the session's table, and SHALL fail with a distinct stable client error for a handle that was never issued, one issued by another session, and one already closed. An invalid handle MUST NOT reach any other session's state or any native memory.

#### Scenario: Closed handle
- **WHEN** any handle-taking call is made with a handle after it was closed
- **THEN** the call fails with `LBJ-client-stale-handle`

#### Scenario: Foreign handle
- **WHEN** a handle issued by one session, or any value whose session part names another session issued in the process, is passed to another session, including a session over the same database
- **THEN** the call fails with `LBJ-client-foreign-handle` without consulting the other session's table, and neither session's state changes

#### Scenario: Never-issued handle
- **WHEN** zero, a negative value, a value whose session part was never issued in the process, or a value of the receiving session that it never issued is passed as a handle
- **THEN** the call fails with `LBJ-client-invalid-handle`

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
- **THEN** later calls with the handle fail with `LBJ-client-stale-handle`, the stream still yields every remaining batch, and the result's bytes are returned only when the stream and its batches are released

### Requirement: Closing a session
Closing a session SHALL be idempotent, reject every later call with the session-closed client error, cancel every running handle and every stream of its handles that has not ended, including exported streams, wait for them to stop within the join timeout, and close every handle and drop every open parameter set. Arrays already handed out by exported streams SHALL stay valid until released.

#### Scenario: Close with open results
- **WHEN** a session with prepared, running, and streaming handles is closed, and a session method is called afterwards
- **THEN** the running handle's run fails with the cancellation diagnostic, every handle is closed, the session's `CLIENT_RESULTS` holders are gone, and the later call fails with `LBJ-client-session-closed`

#### Scenario: Prepare races close
- **WHEN** prepare and session close run concurrently
- **THEN** prepare either fails with `LBJ-client-session-closed` or returns a handle that the close then closed; no handle outlives the closed session

#### Scenario: Exported result outlives its session
- **WHEN** a session that owns its database is closed while a consumer holds an exported stream of one of its handles and one imported batch
- **THEN** the close succeeds without a leak report, the imported batch stays readable, the next `get_next` fails with an error naming the cancellation diagnostic, and releasing the stream and the batch returns the result's bytes

### Requirement: Only client errors cross the boundary
Every failure of a session method SHALL be thrown as the single client exception type, carrying a stable code, a message, and a source span as code-point start and end offsets on the original query, or `-1` for both when the failure has no position. Parser and binder failures SHALL use `LBJ-client-parser` and `LBJ-client-binder`. Unsupported features and execution failures SHALL use their existing stable diagnostic as the code. A JVM `VirtualMachineError` SHALL propagate unchanged. The codes are the public error contract; the client's own codes SHALL be exactly `LBJ-client-parser`, `LBJ-client-binder`, `LBJ-client-open`, `LBJ-client-invalid-handle`, `LBJ-client-foreign-handle`, `LBJ-client-stale-handle`, `LBJ-client-session-closed`, `LBJ-client-invalid-state`, `LBJ-client-invalid-argument`, `LBJ-client-timeout`, `LBJ-client-startup`, `LBJ-client-arrow-conversion` and `LBJ-client-internal`. Messages are not part of the contract: native message text is an oracle only for the native provider's own fixtures.

#### Scenario: Binder error
- **WHEN** `MATCH (x:Nope) RETURN x` is prepared on a database without a table `Nope`
- **THEN** the client error's code is `LBJ-client-binder`, its message names `Nope`, and its span is the binder's span

#### Scenario: Unsupported feature
- **WHEN** a query using an unsupported clause or operator is prepared
- **THEN** the client error's code is that feature's stable diagnostic identifier

#### Scenario: Internal failure
- **WHEN** a session method fails with an unexpected runtime exception
- **THEN** the caller receives a client error with `LBJ-client-internal`, a message naming the original exception type, and no other Java exception type

#### Scenario: The client codes are a closed set
- **WHEN** the client error code constants are listed
- **THEN** they are exactly the thirteen codes of this requirement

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
- **THEN** the call fails with `LBJ-client-invalid-argument` and nothing is allocated

### Requirement: Catalog table
The catalog table SHALL list one row per property of every node table and relationship table, with the table name, the table kind, the property name, its logical type name, its support level, whether it is the primary key, and the access mode the storage reports for an index on that property (today `NATIVE`, `REBUILT`, or `SCAN`), or null when it has none.

#### Scenario: Node table with primary key
- **WHEN** the catalog table is requested for a database with a node table that has a primary-key index
- **THEN** that table's primary-key row has kind `NODE`, primary key true, and the index's current access mode

### Requirement: Completions
Completions for a text and a code-point cursor SHALL return candidates for the word ending at the cursor: Cypher keywords the grammar accepts there, and catalog table, relationship, and property names where it accepts an identifier. Each candidate SHALL carry its kind and the code-point start of the replaced word, match case-insensitively, and be ordered by kind, then name. Malformed or incomplete text MUST NOT fail; a cursor outside the text SHALL fail with the invalid-argument client error.

#### Scenario: Keyword and label candidates
- **WHEN** completions are requested at the end of `MATCH (n) RET`, and of `MATCH (n:Per` on a database with a node table `Person`
- **THEN** the candidates include keyword `RETURN` with replace start 10, and label `Person` with replace start 9

#### Scenario: Malformed text and invalid cursor
- **WHEN** completions are requested at the end of `MATCH (n:)) WHERE`, and with a cursor that is negative or beyond the text's code-point length
- **THEN** the first returns a table, possibly empty, and does not fail; the second fails with `LBJ-client-invalid-argument`

### Requirement: Explain
Explaining a query SHALL prepare it without executing it and return its explanation as one row per line. Mode `0` SHALL return the physical plan explanation and mode `1` the code generation report. Any other mode SHALL fail with the invalid-argument client error. Preparation failures SHALL be reported as for prepare.

#### Scenario: Physical explain
- **WHEN** a supported query is explained with mode `0`, and with mode `2`
- **THEN** the first rows are the lines of the prepared statement's physical explanation with no operator run and no result bytes held; mode `2` fails with `LBJ-client-invalid-argument`

### Requirement: Profile
A prepared handle SHALL run with or without its profile requested; operator times follow processor/pipeline-runtime "Execution profile". A handle whose stream ended SHALL return its profile as one row per pipeline, operator, and metric with its value, also after export and stream release. A handle whose stream has not ended, or that failed or was cancelled, SHALL fail the request with the invalid-state client error. Python `execute(query, profile=True)` and the TUI SHALL run profiled.

#### Scenario: Profile after success, export and release
- **WHEN** the profile of a handle whose stream was read to its end is requested, before and after its export stream is released
- **THEN** it contains a row for every operator of the physical plan with that operator's row metric, and both requests return the same profile

#### Scenario: Profile before run
- **WHEN** the profile of a prepared handle, or of a streaming handle whose stream has not ended, is requested
- **THEN** the call fails with `LBJ-client-invalid-state`

#### Scenario: Python profile has operator times
- **WHEN** a query is executed with `profile=True` and read to its end
- **THEN** its profile's `time_nanos` row is positive for every operator that produced a batch

### Requirement: Memory status table
The memory-status table SHALL list the database budget, the per-query limit, each pool's counters, each current holder with its pool and bytes, the spill directory with the spill quota and the spill bytes on disk, and each running query's spillable, pinned, working and spilled bytes, and SHALL never block reservations or releases. A client result's holder SHALL report the chunk bytes of its result-stream region.

#### Scenario: Result holder listed
- **WHEN** the memory status is requested while a streaming handle holds untaken batches
- **THEN** it contains that result's holder in `CLIENT_RESULTS` with its region's chunk bytes, at least those batches' bytes

#### Scenario: Spill rows
- **WHEN** the memory status is requested on a database without a spill directory, and on one with a spill directory and a 1 GiB quota while a query runs
- **THEN** the first lists one `SPILL` row set named `off` with zero quota and bytes, and the second lists the directory with quota 1,073,741,824 and a `QUERY` row set for the running query

### Requirement: Exporting a result handle
Exporting a streaming handle SHALL fill the given stream with the handle's result stream as main/arrow-export specifies and move the handle to the exported state, at most once; a handle that is not streaming or already exported SHALL fail with the invalid-state client error without touching the address. Once its stream has ended, failed, or been released, an exported handle SHALL hold neither its connection nor its plan, only its state and, after a complete stream, its profile.

#### Scenario: Export a streaming handle
- **WHEN** a streaming handle is exported to a consumer-allocated stream and read to its end
- **THEN** the stream yields the handle's rows, the handle is in the exported state, its connection is closed and its plan no longer referenced, while the handle stays open until closed

#### Scenario: Export in the wrong state
- **WHEN** a prepared, running, failed, or cancelled handle is exported, or an exported handle is exported again
- **THEN** the call fails with `LBJ-client-invalid-state`, the address is untouched, and an earlier stream is unaffected

### Requirement: Startup facts are published
The required JVM options SHALL be listed in one Java-side source, one command-line argument per entry, and SHALL be readable from the distributable jar as a resource before any JVM starts; the launcher's options printout, the startup validator, and the jar manifest SHALL agree with it. The minimum memory budget and the default budget's percentage of physical memory SHALL be a jar resource too, equal to `Limits.MIN_MEMORY_BUDGET_BYTES` and `Limits.DEFAULT_BUFFER_POOL_PERCENT_OF_PHYSICAL`.

#### Scenario: Resource lists the options
- **WHEN** the required-options resource is read from the built jar without starting a JVM, and compared with the startup validator's checked options, the launcher's printout, and the jar manifest's entries
- **THEN** it lists the vector module and native access options, each as one argument, and each source names exactly those options

#### Scenario: Limits resource matches the contract
- **WHEN** the client-limits resource is read from the built jar and compared with `Limits`
- **THEN** it states a minimum budget of 67,108,864 bytes and a default of 80 percent, each equal to its constant

### Requirement: Embedded initialization
The session facade SHALL offer one static initialization call for an embedding launcher, taking a log directory and a log level (`DEBUG`, `INFO`, `WARNING`, `ERROR`, `OFF`). It SHALL run startup validation, apply the level to engine loggers and bundled libraries' logging, route engine logging and Java's standard output and error to the directory, and return the build version. Repeating it with equal arguments SHALL do nothing; different arguments SHALL fail with the invalid-state client error.

#### Scenario: Initialization configures logging
- **WHEN** an embedding JVM calls the initialization with a writable directory and level `INFO`
- **THEN** it returns the build version, an engine log file exists in that directory, and a record logged at `INFO` by engine code is written to it

#### Scenario: Standard streams and library logging are redirected
- **WHEN** engine or library code writes to `System.out` or `System.err` after initialization, and a bundled library logs a warning at level `WARNING`
- **THEN** the text and the warning are written to files in the log directory and nothing to the process's standard streams

#### Scenario: Validation failure
- **WHEN** the initialization runs in a JVM that lacks a required JVM option
- **THEN** it fails with `LBJ-client-startup`, its message naming every missing option, and logging is unchanged

#### Scenario: Repeated or invalid initialization
- **WHEN** the initialization is called a second time with a different level or directory, or with level `TRACE`, or with a log directory that cannot be created or written
- **THEN** the repeat fails with `LBJ-client-invalid-state` and the first configuration stays in effect; the others fail with `LBJ-client-invalid-argument`, naming the directory in the last case

### Requirement: Parameter sets
A session SHALL create parameter sets as handles validated like result handles. Each typed setter SHALL store a value under a non-empty name, replacing an earlier value of that name, and SHALL leave the set unchanged when it fails. Prepare SHALL take a parameter set handle, or zero for none, and SHALL consume a non-zero set whether preparation succeeds or fails. Closing a set that no prepare consumed SHALL remove it from the table.

#### Scenario: Prepare with a parameter set
- **WHEN** a set holds `id` as an `INT64`, and `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with it and run, and a query with a syntax error is prepared with another set
- **THEN** the first result holds the rows for the supplied value; the second fails with `LBJ-client-parser` and creates no handle; both set handles are stale afterwards

#### Scenario: Zero means no parameters
- **WHEN** a query without parameters is prepared with zero
- **THEN** preparation succeeds as before, and a query with a parameter fails with the missing-parameter binder error

#### Scenario: Wrong handle kind and unused sets
- **WHEN** a result handle is passed where a parameter set is expected, or the reverse, and a filled parameter set is closed without a prepare
- **THEN** the first call fails with `LBJ-client-invalid-handle` and neither handle changes; later calls with the closed set fail with `LBJ-client-stale-handle`

### Requirement: Typed parameter setters
Setters SHALL exist for untyped null, `BOOL`, `INT64`, `INT32`, `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `INT128` as two 64-bit words, `DECIMAL(p, s)` as scaled-integer words with precision and scale, `DOUBLE`, `FLOAT`, `DATE` as epoch days, each timestamp type as type name and epoch count in its unit, `INTERVAL` as months, days and microseconds, and `STRING`. `DOUBLE` and `FLOAT` take a Java `double` and `float` and SHALL keep every bit pattern, NaN and infinities included.

#### Scenario: Typed values round-trip
- **WHEN** a set holds `INT8` -5, `UINT16` 65535, `UINT64` with all bits set, `DOUBLE` -0.0 and NaN, `FLOAT` 0.1, `INT128` `-2^127`, `DECIMAL(5, 2)` -123.45, `TIMESTAMP` -1, `TIMESTAMP_NS` `Long.MAX_VALUE`, `TIMESTAMP_TZ` 0, and intervals (1, -2, 3) and with each field at an extreme, and a statement returning them is prepared and run
- **THEN** each column has the setter's type and holds exactly the value or bit pattern set

### Requirement: Parameter setter validation
A setter SHALL fail with the invalid-argument client error for an empty or null name or a string value that is not valid UTF-16; a narrow or unsigned value outside its type's range, the `UINT64` setter taking the value's 64 bits; a decimal with an invalid precision or scale, or a scaled integer whose magnitude reaches `10^p`; or a timestamp type name that is not a timestamp type.

#### Scenario: Invalid setter arguments
- **WHEN** a setter is called with an empty or null name, a string value that is not valid UTF-16, a narrow or unsigned value outside its type's range, a decimal with precision 39, scale above its precision, or scaled integer 10^5 at precision 5, or a timestamp whose type name is `DATE` or `TIMESTAMPTZ`
- **THEN** the call fails with `LBJ-client-invalid-argument` and the set is unchanged

### Requirement: List parameter setter
A session SHALL set a list parameter from primitives only: the nodes in pre-order, each with a kind (null, `BOOL`, `INT64`, `DOUBLE`, `STRING` or list), a list node's element count, the value, and the node's running end in one UTF-8 byte array of the strings, typed per binder/query-binding "Parameter binding" and held as primitive arrays per level. A null array, malformed encoding, invalid UTF-8, or elements of no common type SHALL fail with `LBJ-client-invalid-argument`.

#### Scenario: Typed list
- **WHEN** a set holds `p` as the nodes of `[1, null, "é"]` and `UNWIND $p AS x RETURN x` is prepared with it and run
- **THEN** the rows are the strings `1`, null and `é`

#### Scenario: Mixed list
- **WHEN** the nodes of `[1, true]` are set
- **THEN** the setter fails with `LBJ-client-invalid-argument`, its message names the two incompatible element types, and the set is unchanged

### Requirement: Java connection parameters
`Connection` SHALL prepare, execute and query with an immutable parameter-value object mapping names to null, `BOOL`, the signed and unsigned 8- to 64-bit integer types, `INT128` (`BigInteger`), `DECIMAL` (`BigDecimal`), `DOUBLE`, `FLOAT`, `DATE`, `TIMESTAMP` and its `_SEC`, `_MS`, `_NS` variants (`LocalDateTime`), `TIMESTAMP_TZ` (`Instant`), `INTERVAL` (months, days, microseconds), or `STRING`. Prepare values SHALL be the statement's defaults; execute values override them for one execution.

#### Scenario: One statement, many values
- **WHEN** `MATCH (p:Person) WHERE p.ID = $id RETURN p.ID` is prepared with `id` = 1, executed with `id` = 1, 2 and 3, and then executed without values
- **THEN** each execution returns the row for its own value using the plan built at prepare, and the last returns the row for `id` = 1

#### Scenario: Prepare without values
- **WHEN** a statement with a parameter is prepared without a value for it and executed with one
- **THEN** preparation succeeds without a plan, the execution binds and plans for the supplied value, and explaining the statement before then fails with the missing-parameter binder error

#### Scenario: Interval parameter type
- **WHEN** a statement prepared with an `INTERVAL` value is executed with another `INTERVAL` value
- **THEN** the second execution uses the new value, with no change of the bound type

### Requirement: Java parameter value conversion
A `BigDecimal` SHALL take scale `max(scale, 0)` and precision `max(digits, scale, 1)`, where `digits` counts the digits of its scaled integer at that scale, and SHALL be rejected above precision 38; a `BigInteger` outside the `INT128` range SHALL be rejected. A timestamp value SHALL be rejected with the invalid-parameter error naming the parameter, before anything is prepared, when it has non-zero digits below its type's unit or its epoch count leaves the `INT64` range.

#### Scenario: Decimal parameter types
- **WHEN** `RETURN $d` is executed with `d` as `new BigDecimal("12.340")`, `new BigDecimal("1E+3")` and `new BigDecimal("0.05")`
- **THEN** the column types are `DECIMAL(5, 3)`, `DECIMAL(4, 0)` and `DECIMAL(2, 2)`, each holding the exact value, and a change of precision or scale plans again

#### Scenario: Timestamp parameter types
- **WHEN** `RETURN $t` is executed with `t` as a `TIMESTAMP` `LocalDateTime` of 1969-12-31T23:59:59.999999, as a `TIMESTAMP_MS` `LocalDateTime` of 2020-01-01T00:00:00.123, and as an `Instant` of 1970-01-01T00:00:00Z
- **THEN** the column types are `TIMESTAMP`, `TIMESTAMP_MS` and `TIMESTAMP_TZ`, holding -1, 1577836800123 and 0, and each change of type plans again

#### Scenario: Timestamp precision is not rounded
- **WHEN** a `TIMESTAMP` value with 1 nanosecond, or a `TIMESTAMP_SEC` value with 1 millisecond, is given
- **THEN** it is rejected with the invalid-parameter error naming the parameter, before anything is prepared

### Requirement: Plans follow parameter types
A prepared statement SHALL reuse its plan for every execution whose parameter types equal those it was planned for. An execution with other types SHALL take the plan for its types from the plan cache or bind and plan again, with the same errors a fresh prepare would raise, and the statement SHALL keep the newest plan. A statement with a parameter `SKIP` or `LIMIT` SHALL bind and plan for every execution.

#### Scenario: Type change plans again
- **WHEN** `RETURN $x` prepared with an `INT64` `x` is executed with a `STRING` `x`, a statement is executed with `id` as `INT64` and then `INT8`, and `MATCH (a:Person) WHERE a.ID = $x RETURN a.ID` with `x` as `INT64` and then `DOUBLE`
- **THEN** each changed execution plans again and returns the expected rows and column type, and the next execution with the same types reuses that plan

#### Scenario: Type change that cannot bind
- **WHEN** a statement prepared with `id` as an `INT64` in `p.ID = $id` is executed with a `BOOL` `id`
- **THEN** the execution fails with the binder error a fresh prepare raises for that comparison, and the statement still runs with `INT64` values

#### Scenario: Parameter limit plans per execution
- **WHEN** a statement with `LIMIT $n` runs with `n` = 2 and then `n` = 5
- **THEN** the executions return 2 and 5 rows, each from its own plan

#### Scenario: Reuse does no planning
- **WHEN** a prepared statement runs again with values of the same types
- **THEN** no binding, planning, optimization or mapping happens for that execution

### Requirement: Session time zone
A connection SHALL have a session time zone, UTC by default, that a caller can read and set. A zone SHALL be a region ID or an offset that Spark 4.0.1 accepts, and an invalid zone MUST fail without changing the current one. A statement SHALL use the zone in effect when it is executed, re-binding if the zone changed after it was prepared.

#### Scenario: Default and invalid zone
- **WHEN** a new connection runs `RETURN current_timezone()`, and the session zone is then set to `Nope/Zone`
- **THEN** the result is `UTC`, and the set call fails with an error naming the zone while the zone stays `UTC`

#### Scenario: Prepared statement after a zone change
- **WHEN** a statement extracting `hour` from a `TIMESTAMP_TZ` value `2024-07-01 12:00:00+00:00` is prepared at UTC, and executed after the zone is set to `Asia/Kolkata`
- **THEN** the result is 17

### Requirement: Public Java API
The module `io.github.semyonsinchenko.ladybug4j.main` SHALL export exactly one package unqualified, `io.github.semyonsinchenko.ladybug4j.api`, holding the user API: `Database` (open with a path or a location and options, connect, the admission counters as `Database.AdmissionStatus`, a value class without a public constructor, close), `DatabaseOptions` (string keys and values plus named memory-budget, thread and work-directory settings, and the plugin objects it registers: optimizer rules, result formats, storage providers, byte sources, function libraries and table functions, and the shared memory budget it draws from; each is read back by a public getter, `settings`, `optimizerRules`, `resultFormats`, `storageProviders`, `byteSources`, `functionLibraries` and `tableFunctions`, which the engine's open path reads too), `SharedMemoryBudget` (a budget several databases share, created with its size, reporting its size, used bytes and open databases), `Connection` (time zone, result format, prepare, query, execute, interrupt, close), `PreparedStatement` (query text, explain), `QueryResult` (column count, names and Cypher type names, one export into a caller-allocated Arrow C stream (`exportArrowStream`, which the optional Arrow adapter wraps as a reader) or the units of its result format (`nextUnit`), a non-blocking end probe, cancel, close), `QueryParameters` (the typed values of "Java connection parameters"), `ClientException` (with public constructors from a code and a message, optionally a cause code or a span, which the engine's error mapping uses) and `ClientErrorCodes`. Java has no access level between package and public inside one module, so these getters and constructors stay public rather than behind a shared-secrets accessor. No public signature of the package SHALL name an engine type other than an extension interface of an `spi` package; the API names no other non-JDK type. Every API method SHALL throw only `ClientException`, mapped as "Only client errors cross the boundary" maps session failures, and options SHALL be validated by the same code and with the same messages as "Open options are validated first". The engine types (`main.Database`, `main.Connection`, `main.QueryResult` and the rest of package `main`) SHALL be exported only to `benchmark`; tests reach them from the class path.

#### Scenario: Rows through an Arrow reader
- **WHEN** a statement with a string parameter is prepared through the API, executed, and its result handed to an Arrow reader
- **THEN** the reader yields the hand-checked rows, a second reader request fails with `LBJ-client-invalid-state`, and an execution with other values overrides the prepared default for that run

#### Scenario: Failures carry codes
- **WHEN** a malformed query, an unknown label, an unknown time zone, an out-of-range `INT8` value, an unknown option key or a non-numeric thread count is given, or a missing directory is opened
- **THEN** the API throws `ClientException` with `LBJ-client-parser` (with the span), `LBJ-client-binder`, `LBJ-client-invalid-argument` for the next four, and `LBJ-client-open`

#### Scenario: A closed result is not readable
- **WHEN** a result is closed and then handed to an Arrow reader
- **THEN** the call fails with `LBJ-client-invalid-state`

### Requirement: Result format per connection
A database SHALL register the built-in `arrow` result format, then the formats given through the database options in their order, then, when plugin discovery is on, the discovered result formats; a duplicate format name MUST fail the open with `LBJ-client-invalid-argument`. A connection SHALL have a result format, `arrow` by default, that a caller can read and set; an unknown name MUST fail with `LBJ-client-invalid-argument` without changing the current one. An execution SHALL use the format in effect when it starts. Preparing a statement SHALL check its result columns with the connection's format, and every execution SHALL check them again with the format it uses, so a column the format cannot write fails with the format's diagnostic before the query runs, also for a statement prepared under another format. A result SHALL hand out its units one at a time, or `null` at the end, and only an `arrow` result SHALL be readable through an Arrow reader; a result read one way MUST fail the other way with `LBJ-client-invalid-state`.

#### Scenario: Plugin format through the public API
- **WHEN** a database opens with a test format registered through the options, a connection selects it, and a query's units are taken until `null`
- **THEN** the units hold the query's rows, and an Arrow reader request on that result fails with `LBJ-client-invalid-state`

#### Scenario: Unknown and duplicate formats
- **WHEN** a connection selects the format `nope`, and a database opens with two formats of the same name
- **THEN** the first fails with `LBJ-client-invalid-argument` while the connection stays on `arrow`, and the open fails with `LBJ-client-invalid-argument`

#### Scenario: A format rejects a column before the query runs
- **WHEN** a connection prepares a query returning a `DOUBLE` column under `arrow`, switches to a test format that writes only `INT64`, `STRING` and internal IDs, prepares the same query, and executes the statement prepared under `arrow`
- **THEN** the prepare and the execution fail with the test format's diagnostic and nothing runs, a statement returning only `INT64` executes under the test format, and the `DOUBLE` statement executes after the connection switches back to `arrow`

### Requirement: Storage provider per database
A database SHALL register the built-in `native` storage provider, then the providers given through the database options in their order, then, when plugin discovery is on, the discovered storage providers, and SHALL open its path with the provider the `storage_provider` option names, `native` by default. An unknown provider name or a duplicate name MUST fail the open with `LBJ-client-invalid-argument` before any storage is read.

#### Scenario: Plugin provider through the public API
- **WHEN** a database opens with a test provider over in-memory cities and roads added through the options and `storage_provider` naming it, and a one-hop query is read through an Arrow reader
- **THEN** the reader yields the hand-checked rows

#### Scenario: Unknown and duplicate providers
- **WHEN** a database opens with `storage_provider` set to `nope`, and one opens with an added provider named `native`
- **THEN** both opens fail with `LBJ-client-invalid-argument`

### Requirement: Byte sources per database
A database SHALL register the built-in `file` byte source, then the byte sources given through the database options in their order, then, when plugin discovery is on, the discovered byte sources, and SHALL open a location `scheme://rest` through the source of `scheme`, compared case-insensitively, and a plain path through `file`. A location whose scheme no registered source serves, or a scheme registered twice, MUST fail the open with `LBJ-client-invalid-argument` before anything is read.

#### Scenario: Plugin byte source through the public API
- **WHEN** a database opens at `mem://small` with a test byte source of scheme `mem` added through the options, serving the native benchmark fixture
- **THEN** a count query read through an Arrow reader returns a positive count, and closing the database closes the source

#### Scenario: Unknown and duplicate schemes
- **WHEN** a database opens at `s3://bucket/db` with no `s3` byte source, and one opens with two byte sources of scheme `mem`
- **THEN** both opens fail with `LBJ-client-invalid-argument`, and an absent `mem://` object fails with `LBJ-client-open`

### Requirement: Function libraries per database
A database SHALL bind every statement against its own function registry and its own table-function registry: the built-in functions and table functions, then the function libraries and table functions given through the database options in their order, then, when plugin discovery is on, the discovered ones. A clashing library, function or table-function name, a table function named like a function or a native function, or a function a plugin may not register, MUST fail the open with `LBJ-client-invalid-argument` before anything is read.

#### Scenario: Plugin library through the public API
- **WHEN** a database opens over the benchmark fixture with the test library `math` added through the options, and `MATCH (p:Person) RETURN cube(count(*))` is read through an Arrow reader
- **THEN** it returns one positive value, and opening with two libraries that define the same functions fails with `LBJ-client-invalid-argument`

#### Scenario: Plugin table function and aggregate through the public API
- **WHEN** a database opens over the benchmark fixture with the library `math` and the table function `series` added through the options, and `CALL series(1, 4) RETURN product(value)` is read through an Arrow reader
- **THEN** it returns `24`, and opening with a table function named `show_tables` fails with `LBJ-client-invalid-argument`

### Requirement: Internal failures are diagnosable
When a session method maps an unexpected throwable to the internal client error, it SHALL log that throwable with its stack trace and causes at error level before throwing, keeping stack traces out of the client error's message.

#### Scenario: Internal failure stack trace
- **WHEN** a session method fails with an unexpected runtime exception after embedded initialization
- **THEN** the caller receives the internal client error without a stack trace in its message, and the engine log contains the exception's type, message, and stack trace

### Requirement: Running executions are admitted under a limit
A database SHALL bound the executions of all its connections whose production runs at once by its `max_running_queries` setting, `0` (no limit) by default. An execution SHALL take a slot before its query memory is reserved and give it back when its production ends, including a production that ends by failure or cancellation; a stream parked on an unread result keeps its slot. Executions beyond the limit SHALL wait in arrival order for at most the memory wait timeout, then fail with `LBJ-processor-admission-timeout` without running any operator. With a `max_queued_queries` setting above `0` (the default `0` bounds nothing), an execution that finds that many executions already waiting SHALL fail at once with `LBJ-processor-admission-rejected`, without waiting and without running any operator. A waiting execution MUST end with `LBJ-processor-execution-cancelled` when its connection is interrupted or closed or the database closes. The database SHALL report the limit, the executions running and queued, and the executions admitted, rejected and timed out since open.

#### Scenario: A parked stream holds the only slot
- **WHEN** a database with `max_running_queries` 1 and a 300 ms memory wait runs a query whose result is many times the hand-off, one batch is taken, and a second connection runs a query
- **THEN** the second query fails with `LBJ-processor-admission-timeout` after the wait, the status shows one running execution and one time-out, and after the first result closes the second connection's query runs to completion

#### Scenario: Waiters are served in arrival order
- **WHEN** one slot is held and two executions queue one after the other, and the slot is released twice
- **THEN** the first queued execution is admitted on the first release while the second still waits, and the second on the next release

#### Scenario: A waiting execution is cancelled
- **WHEN** an execution waits for a slot and its connection is interrupted, or the database closes
- **THEN** it fails with `LBJ-processor-execution-cancelled`, leaves the queue, and holds no slot

#### Scenario: A full queue rejects at once
- **WHEN** a database with `max_running_queries` 1 and `max_queued_queries` 1 has one execution running and one waiting, and a third arrives
- **THEN** the third fails at once with `LBJ-processor-admission-rejected`, the status counts one rejection, and the waiting execution is admitted when the running one ends

### Requirement: Starting an execution without waiting
The public `Connection` SHALL start an execution of a prepared statement and return its result without waiting for the first unit; the first `nextUnit` then waits as for any result. The public `QueryResult` SHALL answer, without waiting, whether its production ended successfully and every unit was taken; the answer SHALL be true as soon as `nextUnit` can return the end, also before production released its resources, and SHALL stay true.

#### Scenario: A started result reports its end only when known
- **WHEN** a query is started, then read unit by unit
- **THEN** the start returns before production ends, the result is not exhausted while units remain, and it is exhausted once `nextUnit` returned the end

#### Scenario: Exhaustion is known before production released its resources
- **WHEN** a streamed result is read to its end while the thread ending production is held after it published the end and before it released its resources
- **THEN** the result is exhausted in that window and stays exhausted once production released its resources; a failed result is never exhausted

### Requirement: Cause codes of client errors
A `ClientException` SHALL carry a cause code: for an execution failure, `LBJ-client-value-overflow` for an aggregate overflow or an overflowing function value, `LBJ-client-value-conversion` or `LBJ-client-value-runtime` for the other function value errors, `LBJ-client-unsupported` when an unsupported-feature exception is anywhere in its cause chain, and otherwise the engine's diagnostic id; for every other error, its own error code. An unsupported feature reported before execution SHALL also carry `LBJ-client-unsupported`.

#### Scenario: A division by zero keeps its value-error identity
- **WHEN** a query divides an integer by zero while it runs
- **THEN** the client error's code is the execution failure and its cause code is a `LBJ-client-value-` code

### Requirement: Admission status through the public API
The public `Database` SHALL report, without waiting, its query admission counters: the running limit, the executions running and queued now, and the executions admitted, rejected because the queue was full, and timed out since open.

#### Scenario: Admission counters grow with queries
- **WHEN** a database without a running limit runs a query and then another
- **THEN** its admission status shows limit 0, no running execution once the first result was read to its end, and more admitted executions after the second query than before

### Requirement: Plan cache by query text
A database SHALL keep, for at most `plan_cache_entries` query texts (256 by default, the least recently used evicted), the parsed statement and the planned forms of its successful preparations, one per parameter signature and session time zone, shared by all its connections. A preparation, or an execution whose parameter types differ from its statement's plan, SHALL take a cached form with the same text, signature and zone instead of binding and planning, but only after planner statistics collected for that form's statement equal those it was optimized with; otherwise it SHALL plan again. A plan whose `SKIP` or `LIMIT` reads a parameter value, and a failed preparation, SHALL NOT be cached. `plan_cache_entries` `0` SHALL switch the cache off, and a negative value MUST fail the open with `LBJ-client-invalid-argument`. Closing the database SHALL empty the cache. The database SHALL report the number of cached texts and, since it opened, the preparations served from the cache and the successful preparations that planned, each counted once by why it missed: a text with no planned form (never planned, evicted, or the cache off), a cached text with no form for its signature and zone, a cached form whose re-collected statistics differed, or a text whose plans read a parameter value.

#### Scenario: Another connection reuses the plan
- **WHEN** one connection prepares `MATCH (p:Person) WHERE p.ID = $id RETURN p.firstName` with an `INT64` `id` and runs it, and a second connection of the same database prepares the same text with another `INT64` value
- **THEN** the second preparation binds and plans nothing and returns that person's name

#### Scenario: Different types, zone, or value-dependent plans miss
- **WHEN** the same text is prepared with a `STRING` value after an `INT64` one, under another session time zone, or with `LIMIT $n`
- **THEN** each of these preparations plans, and the next preparation with the same types and zone plans nothing, except the `LIMIT $n` text, which plans every time

#### Scenario: A changed index mode plans again
- **WHEN** a primary-key lookup text is prepared while the `DERIVED` pool is full, so the index rebuild is denied and the key is read by a scan, prepared again before the back-off ends, and prepared after the back-off once the pool has room
- **THEN** the preparation before the back-off ends and the one after it each plan again (the access mode changed to a scan, then back to the rebuilt index), and a further preparation plans nothing

#### Scenario: Hits and misses are counted by reason
- **WHEN** `RETURN $x` is prepared with an `INT64` value, again with another `INT64` value and then with a `STRING` value, and `MATCH (p:Person) RETURN p.ID LIMIT $n` is prepared twice
- **THEN** the database reports one more hit, two more new-text misses (the first of each text), one more new-signature miss, one more value-dependent miss, no more statistics misses, four more plannings and two more cached texts

#### Scenario: Cache off and bounded
- **WHEN** a database opens with `plan_cache_entries` `0` and prepares one text twice, and another with `plan_cache_entries` `2` prepares texts A, B, C and then A again
- **THEN** both preparations of the first database plan, and the second database plans A twice and B and C once

### Requirement: Adaptive re-planning after a one-row part
A `WITH` whose items are all aliased `collect` or `count` results, without grouping keys, `WHERE`, `ORDER BY`, `SKIP` or `LIMIT`, yields exactly one row. When a part with a reading clause follows such a part, an execution of a single query (no `UNION`) SHALL run the query up to that part first, then bind, plan and run the rest preceded by `WITH $p AS alias` per item, with that row's values as parameters, and return the rest's result, equal to the initial plan's. The first such part splits; the rest may split again. The database option `adaptive_plans` (`true` by default) SHALL switch this off.

#### Scenario: Top forum members after the list is known
- **WHEN** `MATCH (f:Forum) WHERE f.score > 1 WITH f ORDER BY f.score DESC, f.id LIMIT 3 WITH collect(f.id) AS top UNWIND top AS tid MATCH (t:Forum {id: tid})-[:HAS_MEMBER]->(p:Person) WITH DISTINCT top, p OPTIONAL MATCH (g:Forum)-[:HAS_MEMBER]->(p) WHERE g.id IN top RETURN p.id, count(g)` runs over a small in-memory graph, interpreted and with eager code generation, at one and three workers, with adaptive plans on and off
- **THEN** both return the hand-derived rows

#### Scenario: Parts that may not yield one row do not split
- **WHEN** a one-row candidate has `WHERE n > 100`, a grouping key, `LIMIT 0`, a `max` item, or no reading clause after it
- **THEN** the query runs its initial plan and lists no plan version

### Requirement: One-row values become parameters of their own type
A synthetic parameter SHALL take its alias's name, prefixed with `_` until it differs from every parameter of the query. Only `count` and `collect` of `BOOL`, `INT64`, `DOUBLE` and `STRING` values SHALL split, and when a value's parameter form has another type than its item (an empty list of numbers), the execution SHALL run the initial plan instead.

#### Scenario: Counts, string lists, colliding aliases and consecutive parts
- **WHEN** a part closed by `WITH count(p) AS n`, one closed by `WITH collect(p.name) AS names`, one whose alias `top` is also a parameter of the query run in every mode, interpreted and with eager code generation, at one and three workers
- **THEN** each returns the hand-derived rows and lists three plan versions

#### Scenario: An empty list of numbers runs the initial plan
- **WHEN** `MATCH (f:Forum) WHERE f.score > 100 WITH collect(f.id) AS ids MATCH (p:Person) WHERE p.id IN ids RETURN p.id` runs
- **THEN** it returns no row and lists no plan version

### Requirement: Plan versions
An adaptively re-planned result SHALL list its plan versions in order: the initial plan, not run; each prefix with its plan and profile; each re-planned rest that split again, not run; and the final rest, whose profile is the result's. Its rendered profile SHALL print every version in that order. `EXPLAIN` SHALL show the initial plan, and a result that ran its initial plan SHALL list no version.

#### Scenario: Versions of a split query
- **WHEN** the top-forum query and a query with two one-row parts in a row run with adaptive plans on and off
- **THEN** with adaptive plans the first lists three versions (the initial plan, the prefix of part 2, the re-planned rest) and its rendered profile starts with the initial plan's version, the second lists five (the initial plan, the first prefix, the first rest not run, the second prefix, the second rest), and without adaptive plans neither lists a version

### Requirement: One statement per query
A connection and a session SHALL prepare and run exactly one statement per query text; a trailing `;` is allowed. Input that parses into several statements SHALL fail after parsing and before binding with the unsupported feature `LBJ-main-multi-statement`, which the session reports as its code, never as `LBJ-client-internal`. Native runs such input statement by statement; running several statements is not supported yet.

#### Scenario: Several statements
- **WHEN** `RETURN 1; RETURN 2;` is prepared on a connection and through a session
- **THEN** the connection throws `UnsupportedFeatureException` with `LBJ-main-multi-statement`, the session a client error with that code, and `RETURN 1;` still prepares
