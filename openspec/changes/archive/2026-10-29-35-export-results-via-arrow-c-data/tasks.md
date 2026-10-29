# Tasks

## 1. Dependency and JVM flags

- [x] 1.1 Add `arrow-c-data` 19.0.0 to `gradle/libs.versions.toml` and as an `implementation` dependency of `:main`, regenerate the `main` lockfile with the locking plugin's documented command, and verify `timeout 600s ./gradlew :main:dependencies --configuration runtimeClasspath --no-daemon` lists `org.apache.arrow:arrow-c-data:19.0.0` with no dynamic version (design D1)
- [x] 1.2 Add `--enable-native-access=ALL-UNNAMED` to the `:main` test task and the application's default JVM arguments; verify with a smoke test that `Data`'s JNI library loads in the container and that the test log has no native-access warning

## 2. Memory layer: export views and live-export holders

- [x] 2.1 Add `PublicationRetain.exportView(allocator, offset, length, onRelease)` over `wrapForeignAllocation`, with the bounds check and a `release0` that only runs `onRelease` (design D2); verify with `common` unit tests: out-of-range and overflowing slices are rejected before a view exists, `onRelease` runs exactly once when the last Arrow reference drops (including references taken by `retain(buf, allocator)`), the underlying owner stays alive and accounted until the publication retain closes, and the address never appears in any public method
- [x] 2.2 Add `MemoryManager.Holder.markLiveExport()` and exclude marked holders from `MemoryManager.close()`'s leak list (design D8); verify with `common` tests that an unmarked holder with bytes is still reported, a marked one is not, and its later release returns the bytes to zero against the closed budget

## 3. Result export core

- [x] 3.1 Add a public read-only publication API on `CollectedTable` that exposes, per worker table and column, the column form, row count, used string bytes, and one publication retain per owner buffer, with every retain closed on failure; verify with `processor` tests that the retains keep the bytes readable after `CollectedTable.close()` and that closing them returns the bytes
- [x] 3.2 Add `ArrowExport` with the logical-type mapping table and the exhaustive `LogicalTypeId` switch, the process-wide export allocator, and the `LBJ-main-arrow-export-type` placeholder (design D4, D9, D10); verify with unit tests that each mapped type yields the format of the spec's mixed-result scenario and that an unmapped type fails before any allocation
- [x] 3.3 Implement `ExportedResult` with its token count, cancelled flag, ordered zero-transition close, and callback-safe failure recording (design D3); verify with unit tests that the source closes exactly once for every release order of the stream and three views, including the stream released first and last, and that an injected close failure is counted and never thrown
- [x] 3.4 Implement `ResultStreamReader` with `EXPORT_BATCH_ROWS` batches that never span worker tables, the per-type view layout of design D4, a reused root and loader, and a per-batch popcount null count; verify with an Arrow Java import round trip of every mapped type against the `QueryResult` accessors, including several worker tables, a batch not starting at row 0 (non-zero first string offset), an empty result (schema, then end of stream), an all-null column, and a 70-row nullable column whose last validity byte has zero tail bits
- [x] 3.5 Implement the export governor and `BOOL` bit packing, counted once as `CopyReason.INTEROP` (design D5); verify that the interop counter grows by exactly the packed bytes once regardless of batches read, that `INT64`/`STRING`/`INTERNAL_ID` exports leave it unchanged, that the exported data buffers' allocation IDs match the result owners' IDs (zero-copy), and that a denied reservation fails with the managed memory error with the stream untouched
- [x] 3.6 Add an allocation-budget test with `ThreadMXBean` for `loadNextBatch` at 1,024 and 65,536 rows of the same columns, and assert equal heap bytes per batch within a documented constant and under a documented per-column budget, with no native allocation in steady state

## 4. Client session export

- [x] 4.1 Add the `EXPORTED` state and implement `exportStream`: a zero address is rejected, the export is built, the state moves `SUCCEEDED → EXPORTED`, `Data.exportArrayStream` is called, and a failure rolls back to `SUCCEEDED`; also implement `closeResult`, session close, and `cancel` on exported entries (design D6, D8); verify with `main` tests for a succeeded export, export before success and a second export failing invalid-state with the address untouched, closing an exported handle (stale afterwards, stream still complete), and session close with a live stream on an owning session (no leak report, values correct, bytes returned on release)
- [x] 4.2 Verify the cancellation path end to end: after one batch of a multi-batch export, a cancel from another thread makes the next `get_next` fail with an error whose text starts with `LBJ-processor-execution-cancelled`, the batch already read stays readable, and releasing it and the stream drains `CLIENT_RESULTS`; record Arrow Java's actual error-code behavior in the test
- [x] 4.3 Add release stress tests:
  - release order permutations, with the stream before and after the arrays;
  - concurrent releases of one export's arrays from several threads, using a fixed seed and bounded iterations;
  - release after `QueryResult`-handle close, and after `Database.close()`;
  - release of an array from a native thread created with `pthread_create` through FFM, whose start routine is the release function pointer, joined with a bounded `pthread_timedjoin_np`, checking that the thread ends detached.
  Each test asserts that `CLIENT_RESULTS` and the export allocator return to their baselines. If the native-thread case shows the thread is not attached, or not detached, stop and escalate (design Risks).
- [x] 4.4 Remove the `LBJ-main-client-export` placeholder and its tests, add the `MainContracts` entries for the export and `LBJ-main-arrow-export-type`, and update the architecture-map lines; verify `MainContractsTest` and `ArchitectureMapTest` pass

## 5. Session tables through Arrow

- [x] 5.1 Make `ClientTable` package-private, drop its public contract entry, and add `TableExport`, which writes a table into Arrow-layout owners under the export governor (design D7); verify with unit tests for `INT64`, `BOOL`, `STRING` with null cells, zero rows, and zeroed validity tails
- [x] 5.2 Switch `catalog`, `completions`, `explain`, `profile`, and `memoryStatus` to their stream-address signatures; verify that the existing session-table tests, rewritten to import the stream with Arrow Java, still pass with the same columns, rows, and order (deterministic catalog twice, `RETURN`@10, `Person`@9, explain lines, profile rows, the result holder in the memory status), that a zero address fails with invalid-argument and allocates nothing, and that `CLIENT_RESULTS` returns to its value before the export after release

## 6. Support matrix and integration gates

- [x] 6.1 Add the per-type `arrowExport` object (`level`, `format`, `copy`) to `SupportMatrix` and regenerate `support-matrix.json` with `writeSupportMatrix`; verify `SupportMatrixTest` passes and the matrix lists A0 for exactly `INT64`, `INT32`, `DATE`, `BOOL` (`INTEROP`), `STRING` (`U`), and `INTERNAL_ID`
- [x] 6.2 Run `timeout 600s ./gradlew :common:test :processor:test :main:test --no-daemon` and verify they pass
- [x] 6.3 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`, verify both pass, and run `git diff --check`
- [x] 6.4 Confirm with `git status --porcelain` that every implementation, test, spec, lockfile, and regenerated manifest file of this change is tracked for the maintainer's commit

## Workflow follow-up

- The maintainer commits from the host; the container cannot commit.
- Archive the change after review, syncing `main/arrow-export` (new), `main/client-session`, and `common/memory-manager` into `openspec/specs/`.
