# Design

## Context

See proposal.md for the motivation. The current state that shapes the approach:

- `QueryProcessor.execute` runs every pipeline through `Task.run`. The caller thread
  coordinates: it submits worker jobs to the database `TaskScheduler`, joins them under the
  query deadline, finalizes, and closes the shared states. The root `ResultCollector` then
  transfers every worker `RowBuffer` into one `CollectedTable` under a `RESULT` scope.
- `Connection.executeAdmitted` holds the `ReadOnlyTransaction`, the query scope, and the
  query governor in one try block on the caller's thread. On success the governor's holder is
  moved whole to `CLIENT_RESULTS` as `result <executionId>`.
- Operators are pull iterators (`getNextTuple`). Their state, including CSR expansion
  continuation, lives in worker-local objects, not in thread locals. So a worker can stop
  after any batch and continue later on another thread.
- `ResultStreamReader` slices finished tables at 64-row boundaries and exports string data
  from byte 0 of the table. `ExportedResult` counts tokens (stream, views, exporting thread)
  and closes everything on the last release.
- `RequiredJvmOptions` already lists the three options for `StartupValidator`; nothing outside
  a running JVM can read it.

## Goals / Non-Goals

**Goals:**
- One streaming path, used by the Java `QueryResult` and by the Arrow export.
- Peak result memory bounded by the hand-off capacity plus one batch per worker.
- A slow or idle consumer never holds scheduler threads.
- Execution resources (snapshot, query scope, governor, connection slot) end with
  production, not with the consumer.

**Non-Goals:**
- Recycling result-batch buffers after the consumer releases them. A batch is a fresh
  `CLIENT_RESULTS` allocation; recycling across release callbacks that may run after the
  database closed is left for a measured follow-up.
- Order across workers. With several workers, batches interleave in publication order.
- Arrow dictionary export and any new logical type beyond the fixed-width ones listed in the
  arrow-export delta.

## Decisions

### D1. A result batch is the unit of hand-off and of export

The root collector's worker appends into a worker-local *result batch*: one `RowBuffer`
whose buffers it owns alone. The batch is published when it reaches
`RESULT_BATCH_ROWS = 16_384` rows, or when a string column's bytes pass
`RESULT_BATCH_STRING_BYTES = 8 MiB`. The checks run at block boundaries of the expansion
loop, so one append can overshoot the byte bound by at most one block. A worker's last batch
is published when its morsels run out. One result batch becomes exactly one Arrow array:
string offsets start at zero, and every buffer covers only its batch.

The constants are package-private in `processor`, next to the collector. They are not
contract constants.

- *Alternative:* keep slicing a large table at export. Rejected: peak memory stays the
  whole result, and slices of shared string buffers are the quadratic `nbytes` problem.
- *Alternative:* hand off every 2,048-row pipeline batch. Rejected: Python and Arrow
  per-batch overhead dominates at that size, and a pipeline batch is a reused worker
  buffer, not an owned one.

New batches start at the worker's previous batch capacity, so steady-state streaming does
one allocation set per batch and no geometric `GROW` copies of fixed-width columns.

`CollectedTable` is replaced by `ResultBatch`, a public `processor` class with the typed
accessors of today's table, row-indexed within the batch, plus `publish()` for export. A
`ResultBatch` holds independent retains and stays valid after the stream and the database
close, until its own `close()`.

### D2. Bounded hand-off with parked workers

The root pipeline's shared collector state holds a `ResultHandOff`. It is a bounded FIFO of
published batches, with capacity `2 × workers` (minimum 2), plus the stream's terminal
state: running, ended, or failed with its first error. A single lock guards the hand-off
state and its condition. The lock is never held across execution, I/O, or a release
callback.

A worker with a full batch tries to publish:

- If the hand-off has a free slot, it enqueues the batch and starts a new one.
- If the hand-off is full, the worker keeps its full batch and records itself as
  *parked*. Its job returns, and the scheduler thread is free. Its operator local states,
  result sets, and current morsel stay in its `WorkerContext`.
- When the consumer takes a batch, it resubmits one parked worker to the scheduler. The
  resumed job first publishes the held batch, then continues `getNextTuple`.

Resubmission through the executor queue creates the happens-before edge between the parking
and resuming threads.

- *Alternative:* block the producer on the full queue under the query deadline. This is
  simpler, but every root worker of an idle TUI result would pin a scheduler thread for up to
  the 10-minute query timeout, which starves every other query on the database. Rejected.
- *Alternative:* a dedicated coordinator thread per stream. Rejected: unbounded threads,
  and it still needs parking to free the workers.

Worker CPU time and the `TaskWorkerEvent` are measured per run segment and summed into the
worker's profile when it finishes. Page pins follow the existing rule (released per batch or
morsel by the operators), so a parked worker holds at most what it holds between two
batches today.

### D3. Who coordinates the root pipeline

Pipelines below the root still run through `Task.run` on the caller's thread, unchanged.
The root pipeline runs through a new `StreamingTask` that has no waiting coordinator. Its
coordination duties move to whichever thread observes the event:

- **Start:** the caller (`Connection.execute`) creates the shared states, submits the
  workers, and waits on the hand-off until the first batch, the end, or a failure. The
  wait is bounded by the query deadline.
- **Worker exit:** the worker that exits last, by completion or failure, while no worker is
  parked or running, *ends production*. It combines the profile, finalizes the collector by
  marking the hand-off ended, closes the shared states in reverse operator-ID order, and
  runs the execution cleanup in D4. A failure is recorded as the hand-off's first error, and
  every queued batch is closed undelivered.
- **Cancellation** (consumer close, handle cancel, session close, database close, deadline):
  sets the context's cancellation flag and marks the hand-off failed. If no worker is
  running, the canceller ends production itself. Otherwise the last running worker ends it
  at its next cancellation check. Parked workers are discarded: their held batches and
  local states are closed by whoever ends production.

An atomic count of running workers, with one compare-and-set winner, ends production
exactly once.

Join timeouts keep their meaning. `ResultStream.close()` waits on the hand-off condition for
production to end, up to the join timeout. When it times out, it fails with the execution
timeout diagnostic. The abandoned worker still ends production when it next observes the
flag.

The query deadline is checked by the consumer's waits and by workers once per batch. It
covers production only. After production ends, queued batches have no deadline.

### D4. Execution lifetime moves out of the try block

`Connection` gains a package-private `StreamingExecution`. It owns the transaction, query
scope, query governor, execution context, the connection's execution slot, and the
`QueryEvent`. Its `endProduction(failure)` performs today's tail of `executeAdmitted`:

1. close the query scope;
2. commit the query event;
3. close the governor;
4. release the slot;
5. call `database.executionFinished`.

It runs exactly once, on the thread from D3. `Database.close()` already cancels registered
executions. It now also waits, bounded by the join timeout, for their production to end. It
never waits for a consumer.

### D5. Result memory is reserved in `CLIENT_RESULTS` from the start

Before the root pipeline starts, the execution creates the `CLIENT_RESULTS` governor and
holder `result <executionId>`, limited by the per-query limit. Result batches are allocated
under it, in one `RESULT` scope per execution, never in the query scope. This removes the
whole-holder move (`moveToClientResults`) and its byte-equality check. The query's
`EXECUTION` holder never sees result bytes.

The holder's lifetime uses the token counting that `ExportedResult` already does, moved into
a `ResultHolder` shared by both consumers. It holds one token for the stream, one per taken
batch, and one per live export view. The last token closes the result scope and the
governor. A batch that is never taken is closed by whoever ends the stream.

`markLiveExport` stays per holder. Database close does not report a live export as a leak,
and still reports an unclosed Java `QueryResult` as one.

### D6. Java API: forward-only `QueryResult`

```text
QueryResult (AutoCloseable)
  columnCount(), columnName(c), columnType(c), executionId()
  ResultBatch next()      // null at end; throws QueryExecutionException / ExecutionTimeoutException
  QueryProfile profile()  // IllegalStateException until production ended
  String renderProfile()
  close()                 // cancels if unfinished, releases untaken batches, bounded wait
```

`next()` is single-consumer, like native `QueryResult`. A concurrent call throws
`IllegalStateException`. Existing tests that read rows randomly drain the result through a
`main` test fixture, `QueryResults.materialize(result)`, which returns the rows as Java
values. The fixture copies values on purpose; it is test-only. `processor` tests use the
same pattern over `ResultStream`, and `CollectedTables` becomes `ResultBatches`.

`Connection.execute` returns once the first batch is ready, the stream ended, or the run
failed. The connection's execution slot stays claimed until production ends.

### D7. Arrow stream over the live result

`ResultStreamReader` takes batches from a small `BatchSource` interface. This is a real
boundary with two implementations:

- the live `QueryResult` stream;
- a fixed list, for session tables (`ClientTable` builds one `ResultBatch`-shaped table).

`loadNextBatch` does the following:

- It claims a single-consumer flag by compare-and-set. If the flag is held, it throws an
  `IOException` whose text starts with `LBJ-client-invalid-state`.
- It takes the next batch. The wait is bounded and wakes on cancel.
- It registers the batch's retains with the export, then builds the field nodes and views:
  one view per buffer, whole batch, offset 0.

Boolean columns are packed into an export-owned bitmap per batch, counted and reported to
the memory status as that batch is handed out. One all-valid child bitmap of
`RESULT_BATCH_ROWS` bits is allocated once per export and shared by every internal-ID
child.

Failures become an `IOException` subclass whose `toString()` is the message. The message
starts with the stable diagnostic of the first failure: cancellation, execution timeout, or
the failing operator's error. Arrow Java's exporter turns that into `EIO` and the
`get_last_error` text, as it already does for cancellation.

New fixed layouts `FIXED_2` and `FIXED_1` cover `INT16`, `UINT16`, `INT8`, and `UINT8`.
`DOUBLE`, `UINT64`, `FLOAT`, and `UINT32` reuse `FIXED_8` and `FIXED_4`. All are zero-copy.

### D8. Export coverage is checked at prepare

`PreparedStatement` creation in `main` checks every root result column against
`ArrowExport.mapping` and fails with `LBJ-main-arrow-export-type`. This check lives in
`main` because `processor` must not depend on the export mapping. A test enumerates every
`LogicalTypeId` whose `VectorLayouts.of` form is supported and that the binder can project,
and asserts that it has a mapping. The `switch` in `mapping` stays exhaustive, with no
`default`.

### D9. Live-export registry

`ArrowExport` holds the process-wide allocator. It also gets one `AtomicLong` of live exports:

- incremented when a stream is committed, and decremented in the reader's
  `closeReadSource`;
- incremented once per array handed out, and decremented when that array's last view token
  drops. A per-batch token in `ExportedResult` tracks this.

`ClientSession.liveExportCount()` is static and reads it. This is process-wide state by
necessity: exports outlive sessions and databases, and the JVM-shutdown decision is
process-wide. It carries a count only, no ownership.

### D10. Exported handles drop their execution; profile survives

`Entry.connection` and `Entry.statement` become volatile and nullable. When production ends,
the stream callback renders the profile table into a small `ClientTable` kept on the entry,
then clears the connection and plan references. `profile(handle)` reads the kept table.
Handle states:

- `SUCCEEDED` becomes `STREAMING`;
- `EXPORTED` stays;
- a separate `streamEnded` flag gates the profile.

Closing an exported handle detaches it and leaves the stream running. Closing the session
cancels every unfinished stream of its handles, including exported ones.

### D11. One published source for JVM options; named JNI load failure

The single source is a jar resource, `io/github/semyonsinchenko/ladybug4j/main/jvm-options`,
with one argument per line:

- `--add-modules=jdk.incubator.vector`
- `--enable-native-access=ALL-UNNAMED`
- `--add-opens=java.base/java.nio=ALL-UNNAMED`

`RequiredJvmOptions` loads it. `Launcher --jvm-options` prints it. A build test checks that
the jar manifest's `Enable-Native-Access` and `Add-Opens` entries match it. Python (change
39) reads the resource from the jar with `zipfile` before starting the JVM.

`ArrowExport.ensureLoaded()` catches the loader's failure and rethrows it as a new stable
`MainContracts` diagnostic, `LBJ-main-arrow-jni-load`. The message names
`java.io.tmpdir`, the directory Arrow's `JniLoader` extracts into, and whether it exists and
is writable. The failure is mapped to a client error before the stream struct is touched.

### D12. AGENTS.md memory rule

The rule "A client result owns independently retained leases and remains valid after
query-scope cleanup until `QueryResult.close()`" becomes: "A client result is a stream whose
production lives until it ends or is closed; every batch taken from it owns independently
retained leases and remains valid after query-scope, stream, and database cleanup until the
batch is closed or its Arrow array is released." The proposal records this edit as directed
by the maintainer.

### D13. Child JVMs in check tests

Two scenarios need a fresh JVM: an exit while exports are live, and a first export whose JNI
library cannot be extracted (a library once loaded stays loaded). The baseline rule forbade any
process start from check tests. The maintainer accepted narrowing it: one test helper,
`ForkedJvm.run`, starts the running JDK's own `java` with the published options and the test
class path, waits a bounded time, and kills a child that overruns. The native-process gate
allows `ProcessBuilder.start` only in that method; native oracles stay forbidden.

- *Alternative:* an opt-in Gradle task outside `check`. Rejected: the bridge's exit and JNI
  failure paths would then go untested by the gate that every change runs.

## Risks / Trade-offs

- [Parking adds cross-thread resumption of operator state] → Workers already keep all state
  in worker-local objects. A test resumes a high-degree extend and a hash-join probe on
  different threads and checks exact-once output. An architecture check confirms that
  `processor` uses no `ThreadLocal`.
- [Ending production on a worker thread runs cleanup and JFR commit off the caller] → The
  cleanup code paths are unchanged; only the thread differs. Failures in cleanup are attached
  to the hand-off's first error, or become it, and never escape a worker job silently.
- [Multi-worker results lose their stable worker-order concatenation] → The spec only
  guaranteed the multiset. Tests that compared ordered multi-worker output switch to multiset
  comparison.
- [A consumer that never calls `next()` or `close()` keeps its untaken batches] → They are
  bounded by the hand-off capacity. The holder is listed in the memory status. Database close
  reports a non-exported one as a leak, as today.
- [The 10-minute query deadline now also bounds idle consumers before production ends] →
  This is deliberate, because every wait is bounded. A TUI that wants to page slowly reads
  ahead or re-runs the query.
- [Result batches press on the page cache] → A query's `EXECUTION` floor is reserved at
  admission but a streaming execution uses little of it, while its result batches reserve fresh
  `CLIENT_RESULTS` bytes during the run. Under a tight budget those reservations can evict the
  page cache's last block, and the next page miss then fails with the page-access memory-limit
  diagnostic instead of a budget denial. Both are the managed memory error the memory-manager
  spec allows; `concurrentQueriesNeverExceedTheBudget` accepts both. Letting result batches draw
  on the unused floor, or a page-cache minimum, is left for a measured follow-up.
- [Per-batch allocation instead of reuse] → The allocation is bounded at one set per 16,384
  rows and counted. A recycling pool is a non-goal until a measurement asks for it.
- [Many test call sites change with the forward-only API] → The `QueryResults.materialize`
  fixture keeps each test edit mechanical.
