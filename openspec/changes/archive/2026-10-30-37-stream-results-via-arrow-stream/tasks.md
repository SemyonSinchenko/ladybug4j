# Tasks

## 1. Result batches in the processor

- [x] 1.1 Replace `CollectedTable` with the public `ResultBatch` (one `RowBuffer`, its own `RESULT`-scope retains, typed accessors row-indexed within the batch, `publish()` with whole-batch buffers and string offsets from zero). Turn the `CollectedTables` test fixture into `ResultBatches`. Verify that `CollectedTablePublicationTest`, renamed to `ResultBatchPublicationTest`, passes, including a per-batch string-offset and bytes-length case.
- [x] 1.2 Add `RESULT_BATCH_ROWS` (16,384) and `RESULT_BATCH_STRING_BYTES` (8 MiB) next to the collector, and make the root collector worker cut result batches at block boundaries, sized from the previous batch. Verify with a unit test that asserts the batch row counts, the byte-bound cut, and that no fixed-width `GROW` copy happens after the first batch.

## 2. Hand-off, parking, and streaming coordination

- [x] 2.1 Implement `ResultHandOff`: a bounded FIFO with capacity `2 × workers` (minimum 2), a terminal state (running, ended, or failed with the first error), and one lock and condition never held across execution. Verify with unit tests for capacity, FIFO order, first-error-wins, closing untaken batches on failure, and bounded waits that wake on cancel.
- [x] 2.2 Make a root worker job resumable. It parks when the hand-off is full, keeping its `WorkerContext`, local states, current morsel, and held batch. It is resubmitted when the consumer takes a batch, and a resumed job publishes its held batch first. Profile CPU time and the `TaskWorkerEvent` per run segment. Verify with tests that park and resume a high-degree extend and a hash-join probe on different scheduler threads, and check exact-once, in-order edges and equal counters.
- [x] 2.3 Add `StreamingTask` for the root pipeline. Dependency pipelines still run through `Task.run`. A running-worker count decides the one thread that ends production by completion, failure, or cancellation. That thread finalizes, closes the shared states in reverse operator-ID order, and closes parked workers' states. Verify with multi-worker tests: finalize runs once, the build side completes before the first batch, and a failure discards untaken batches.
- [x] 2.4 Add the processor-side `ResultStream` (`next()`, `close()`, and production-ended notification). The query deadline is checked by the consumer's waits and by workers once per batch, and covers production only. `close()` cancels and waits up to the join timeout. Verify the pipeline-runtime scenarios: slow consumer bounds memory, consumer pause past the deadline, no deadline once production finished, close after one batch, close with parked workers, and cancellation while waiting.
- [x] 2.5 Verify that parked workers free scheduler threads: with every root worker parked, a second query on the same scheduler completes. Add an architecture check that `processor` uses no `ThreadLocal`.
- [x] 2.6 Add the allocation-budget test for steady-state streaming (`ThreadMXBean`). Native allocations must equal result batches × buffers per batch, and per-pipeline-batch heap bytes must stay within the shell constant. Update `PipelineRuntimeTest`, `RegionStageTest`, `JoinTestPlans`, and `ProcessorContractsTest` to read through `ResultStream`, comparing multi-worker results as multisets. Verify with `timeout 600s ./gradlew :processor:test --no-daemon`.

## 3. Execution lifetime and result memory in main

- [x] 3.1 Add `StreamingExecution` in `main`. It owns the transaction, query scope, query governor, context, connection slot, and `QueryEvent`, and runs today's `executeAdmitted` tail exactly once at the end of production. Verify with `ConnectionCloseTest` additions: the connection is reusable once production ended with batches still untaken, and a failure before the first batch fails `execute` with no result holder.
- [x] 3.2 Reserve result batches under a `CLIENT_RESULTS` governor and holder `result <executionId>`, created before the root pipeline starts, and remove `moveToClientResults`. Share the token-counting holder lifetime (`ResultHolder`) between the Java result and the export. Verify the memory-manager scenarios in `DatabaseMemoryTest`: the result survives query cleanup, batches are never under `EXECUTION`, a failed query leaves no client bytes, and close returns the bytes.
- [x] 3.3 Rework `QueryResult` to be forward-only (`next()` returns a `ResultBatch` or null; single consumer; `profile()` only after production ended; `close()` cancels and releases untaken batches). Add the `QueryResults.materialize` test fixture. Migrate `ReadOnlyApiTest`, `JfrEventsTest`, `DatabaseMemoryTest`, `InterruptSafeDatabaseTest`, `DatabasePageCacheTest`, `CodegenModesTest`, `PipelineFixture`, `QueryProfilerTest`, and the JMH benchmarks. Verify with `timeout 600s ./gradlew :main:test :benchmark:test --no-daemon` and `:main:jmhClasses`.
- [x] 3.4 Make `Database.close()` cancel live streams and wait, bounded by the join timeout, for their production to end, without waiting for consumers. Verify with tests that a parked stream's resources are released at close, that the next `next()` fails with the cancellation diagnostic, and that an unclosed Java result is still reported as a leak.

## 4. Arrow export over the live stream

- [x] 4.1 Add export mappings and layouts (`FIXED_2` and `FIXED_1`) for `INT16`, `INT8`, `UINT64`, `UINT32`, `UINT16`, `UINT8`, `DOUBLE`, and `FLOAT`. Check every root result column at `PreparedStatement` creation and fail with `LBJ-main-arrow-export-type`. Verify with a schema test for the new format strings, a prepare-time rejection test, and a coverage test over every projectable `LogicalTypeId` with a supported vector layout.
- [x] 4.2 Rework `ResultStreamReader` over a `BatchSource` (the live stream, or a fixed list for session tables). Each result batch becomes one array of whole-batch views. Pack `BOOL` per batch, counted and reported as each batch is handed out. Allocate one shared all-valid ID child bitmap per export. Verify with `ArrowExportTest` and `ClientExportTest`: one array per batch, per-batch string buffers, Boolean copy counted per batch, no page-cache addresses, and session tables unchanged.
- [x] 4.3 Add the single-consumer guard on `get_next`, and map stream failures to an `IOException` whose text starts with the stable diagnostic of the first failure. Verify with tests for concurrent `get_next`, an error after the first batch, cancel during a blocked `get_next`, and `get_next` after database close.
- [x] 4.4 Add the process-wide live-export count in `ArrowExport` (streams from commit to release, and arrays from `get_next` to last-view release), and expose it as `ClientSession.liveExportCount()`. Verify with the count-follows-releases test and the count-after-database-close test.
- [x] 4.5 Update the export allocation-budget test to 1,024- and 16,384-row batches, asserting no native allocation for fixed-width batches. Verify with `timeout 600s ./gradlew :main:test --tests '*ArrowExport*' --no-daemon`.

## 5. Client session

- [x] 5.1 Change the handle states (`SUCCEEDED` becomes `STREAMING`, plus a stream-ended flag). `run` returns at the first batch, the end, or a failure. Exporting requires a streaming handle. Closing an exported handle detaches it, and closing the session cancels every unfinished stream, exported ones included. Verify the client-session scenarios in `ClientSessionTest` and `ClientExportTest`: run, cancel, close of a result, session close, and export.
- [x] 5.2 When production ends, render the profile table onto the entry and clear its connection and plan references. Verify the profile scenarios, including after export and release, and that an exported handle's connection is closed at stream end.
- [x] 5.3 Add the bridge stress tests: release order, release from foreign unattached threads, GC-driven release, exit with live arrays (a forked JVM that exits with live exports, under `timeout`), and cancellation during `get_next`, each with a fixed seed and bounded time. Verify with `timeout 600s ./gradlew :main:test --tests '*Stress*' --no-daemon`.

## 6. Launcher contract and JNI diagnostic

- [x] 6.1 Add the `jvm-options` resource (one argument per line, `=` forms). Make `RequiredJvmOptions` load it, add `Launcher --jvm-options`, and check that the jar manifest's `Enable-Native-Access` and `Add-Opens` match it. Verify with a test that reads the resource from the built jar without a JVM launch, and with `StartupValidator` tests.
- [x] 6.2 Add `MainContracts` diagnostic `LBJ-main-arrow-jni-load`, and wrap `ArrowExport.ensureLoaded()` failures with a message naming `java.io.tmpdir` and whether it exists and is writable. Map the failure to a client error before the stream struct is touched. Verify with a forked-JVM test (under `timeout`) whose `java.io.tmpdir` is unwritable.

## 7. Contracts, matrix, and guide

- [x] 7.1 Update the `LBJ-main-arrow-export` support entry's A0 scope text (streamed, per-batch buffers, new types). Regenerate `support-matrix.json` and `build-manifest.json` with the project's generator. Verify that the support-matrix test passes and that the diff lists A0 exactly for the 14 types.
- [x] 7.2 Update the AGENTS.md memory rule as recorded in design D12, and update the Javadoc of `QueryResult`, `ResultBatch`, `ClientSession`, and `ExportedResult` for the streaming lifetime. Verify with `git diff AGENTS.md` and by checking that no stale "until `QueryResult.close()`" claim remains (`grep -rn "QueryResult.close" --include=*.java --include=*.md`).

## 8. Integration gates

- [x] 8.1 Run `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`. Rerun known flaky tests alone before attributing failures to the change.
- [x] 8.2 Validate the change with `openspec validate 37-stream-results-via-arrow-stream --strict`, and confirm with `git status --porcelain` that nothing belonging to the change is untracked.

## Workflow follow-up

- The maintainer commits from the host. The container cannot commit.
- Archive the change after review, which syncs the four spec deltas into the main specs.
