# Spec Delta

## ADDED Requirements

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

## MODIFIED Requirements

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
The memory-status table SHALL list the database budget, the per-query limit, each pool's counters, and each current holder with its pool and bytes, and SHALL never block reservations or releases.

#### Scenario: Result holder listed
- **WHEN** the memory status is requested while a streaming handle holds untaken batches
- **THEN** it contains that result's holder in `CLIENT_RESULTS` with those batches' bytes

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
