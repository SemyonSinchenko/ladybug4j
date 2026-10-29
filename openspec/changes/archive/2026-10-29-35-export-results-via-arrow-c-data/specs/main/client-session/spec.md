# Spec Delta

## ADDED Requirements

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

## MODIFIED Requirements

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

## REMOVED Requirements

### Requirement: Arrow export is a placeholder
**Reason**: Change 35 implements Arrow export; the placeholder diagnostic is withdrawn.
**Migration**: Use the exporting requirement of this capability and the `main/arrow-export` capability.
