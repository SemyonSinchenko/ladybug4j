# client-session Specification

## Purpose

The single foreign-facing facade of Ladybug4j. In-process clients such as the Python package and its TUI pass only primitives and strings in. They get back opaque handles, tables, and one stable exception type, so no other Java object, generic, or exception crosses the boundary.

## Requirements

### Requirement: Session open and ownership
A client session SHALL be opened either from a database path, in which case it owns the database it opens, or over an already open database, which it borrows. Closing a session SHALL close an owned database after the session's results, and SHALL leave a borrowed database open.

#### Scenario: Owned database closes with the session
- **WHEN** a session opened from a path is closed
- **THEN** its database is closed after every result of the session was closed

#### Scenario: Borrowed database stays open
- **WHEN** a session opened over an open database is closed
- **THEN** the database stays open and accepts new connections and sessions

#### Scenario: Open failure is a client error
- **WHEN** a session is opened from a path that has a pending WAL artifact or is not a supported database
- **THEN** opening fails with a client error carrying a stable code, and no session or database stays open

### Requirement: Prepare returns a handle before execution
Preparing a query SHALL parse, bind, plan, optimize, map, and lower it on the caller's thread, and SHALL then return a new result handle in the prepared state. Nothing is executed until the handle is run. A query that fails to prepare SHALL return no handle and leave no table entry.

#### Scenario: Handle exists before execution
- **WHEN** a supported read query is prepared
- **THEN** a handle is returned, no operator has run, and no bytes are held in `CLIENT_RESULTS` for it

#### Scenario: Syntax error with span
- **WHEN** a query with a syntax error is prepared
- **THEN** preparation fails with a client error whose message is the native parser text and whose span locates the offending token in code points of the original query, and no handle is created

### Requirement: Parameters are unsupported until they can be bound
A parameter address of zero SHALL mean no parameters. A non-zero parameter address SHALL fail with a stable unsupported-feature client error before parsing, without reading the address.

#### Scenario: Non-zero parameter address
- **WHEN** a query is prepared with a non-zero parameter address
- **THEN** preparation fails with the client-session parameter diagnostic, the address is never dereferenced, and no handle is created

### Requirement: Run executes on the caller's thread
Running a prepared handle SHALL execute the query on the calling thread, return once the rows are held by the handle, and be bounded by the database's query timeout. A handle SHALL be run at most once; running it again, or concurrently from a second thread, SHALL fail with an invalid-state client error and leave the first run unaffected.

#### Scenario: Successful run holds the result
- **WHEN** a prepared handle is run and the query succeeds
- **THEN** the handle is in the succeeded state and its rows are held in `CLIENT_RESULTS` under the result's holder until the handle is closed

#### Scenario: Second run is rejected
- **WHEN** a handle that already ran, or that is running on another thread, is run
- **THEN** the call fails with the invalid-state client error and the earlier run's state and result are unchanged

#### Scenario: Execution failure keeps the handle
- **WHEN** a run fails during execution
- **THEN** the run fails with a client error carrying the execution's stable diagnostic, the handle is in the failed state, holds no result bytes, and still needs to be closed

### Requirement: Cancellation from any thread
Cancelling a handle SHALL be callable from any thread and SHALL NOT wait for the execution to stop. Cancelling a prepared handle SHALL make its later run fail with the cancellation diagnostic. Cancelling a running handle SHALL stop the execution, including one that has not yet started its operators. Cancelling an exported handle SHALL stop its stream as specified for exported streams. Cancelling a succeeded, failed, or cancelled handle SHALL do nothing.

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
- **WHEN** a succeeded handle is cancelled
- **THEN** the call does nothing and the result stays readable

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
Closing a handle SHALL cancel it if it is running, wait for the run to stop within the join timeout, release its result bytes exactly once, and remove it from the table. A close that times out SHALL fail with the client timeout diagnostic, and the run SHALL then release the result itself when it ends. Closing an exported handle SHALL remove it from the table without releasing the result, which stays valid until its export is fully released.

#### Scenario: Close releases client results
- **WHEN** a succeeded handle is closed
- **THEN** its holder disappears from the memory status and `CLIENT_RESULTS` current bytes drop by the result's bytes

#### Scenario: Close while running
- **WHEN** a handle is closed by one thread while another thread runs it
- **THEN** the run fails with the cancellation diagnostic, the close returns after it stopped, and no result bytes remain held

#### Scenario: Close an exported handle
- **WHEN** an exported handle is closed while the consumer still holds its stream
- **THEN** later calls with the handle fail with the stale-handle client error, the stream still yields every batch, and the result's bytes are returned only when the stream and its batches are released

### Requirement: Closing a session
Closing a session SHALL be idempotent, reject every later call with the session-closed client error, cancel every running handle, wait for the runs to stop within the join timeout, and close every handle. Results that were exported through the Arrow interface SHALL stay valid until released, and their streams SHALL keep yielding batches.

#### Scenario: Close with open results
- **WHEN** a session with prepared, running, and succeeded handles is closed
- **THEN** the running handle's run fails with the cancellation diagnostic, every handle is closed, and the session's `CLIENT_RESULTS` holders are gone

#### Scenario: Calls after close
- **WHEN** any session method is called after the session closed
- **THEN** it fails with the session-closed client error

#### Scenario: Prepare races close
- **WHEN** prepare and session close run concurrently
- **THEN** prepare either fails with the session-closed client error or returns a handle that the close then closed; no handle outlives the closed session

#### Scenario: Exported result outlives its session
- **WHEN** a session that owns its database is closed while a consumer holds an exported stream of one of its handles
- **THEN** the close succeeds without a leak report, the consumer reads every remaining batch correctly, and releasing the stream and its batches returns the result's bytes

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
The profile of a succeeded handle SHALL list its execution profile as one row per pipeline, operator, and metric, with the metric's value. Requesting the profile of a handle that has not succeeded SHALL fail with the invalid-state client error.

#### Scenario: Profile after success
- **WHEN** the profile of a succeeded handle is requested
- **THEN** it contains a row for every operator of the physical plan with that operator's row metric

#### Scenario: Profile before run
- **WHEN** the profile of a prepared handle is requested
- **THEN** the call fails with the invalid-state client error

### Requirement: Memory status table
The memory-status table SHALL list the database budget, the per-query limit, each pool's counters, and each current holder with its pool and bytes, and SHALL never block reservations or releases.

#### Scenario: Result holder listed
- **WHEN** the memory status is requested while a succeeded handle is open
- **THEN** it contains that result's holder in `CLIENT_RESULTS` with the result's bytes

### Requirement: Exporting a result handle
Exporting a succeeded handle SHALL fill the given stream with the handle's result as specified by the Arrow export capability, and move the handle to the exported state. A handle SHALL be exported at most once. Exporting a handle that has not succeeded, or that was already exported, SHALL fail with the invalid-state client error without touching the address.

#### Scenario: Export a succeeded handle
- **WHEN** a succeeded handle is exported to a consumer-allocated stream
- **THEN** the stream yields the handle's rows, and the handle is in the exported state

#### Scenario: Export before success
- **WHEN** a prepared, running, failed, or cancelled handle is exported
- **THEN** the call fails with the invalid-state client error and the address is untouched

#### Scenario: Second export
- **WHEN** an exported handle is exported again
- **THEN** the call fails with the invalid-state client error, and the first stream is unaffected

### Requirement: Cancelling an exported stream
Cancelling an exported handle SHALL make every later batch request on its stream fail with an error naming the cancellation diagnostic, SHALL NOT wait for the consumer, and SHALL leave batches already handed out valid until released.

#### Scenario: Cancel between batches
- **WHEN** a consumer has read one batch of a multi-batch export and the handle is cancelled from another thread
- **THEN** the next batch request fails with an error naming the cancellation diagnostic, the batch already read stays readable, and releasing it and the stream returns the result's bytes
