# Tasks

## 1. Shared cache core

- [x] 1.1 Add the package-private `PageState` helpers (state, referenced, pin count, frame index, overflow check) and `BufferManager` with its `PAGE_CACHE` child governor named `page cache`, the whole-file lease, and the state array reserved through the holder at construction (D1, D2). Done when a `PageStateTest` covers every transition and pin-count overflow, and a `BufferManagerTest` shows the state-array bytes in `PAGE_CACHE` and an open denied by a too-small share failing with the managed memory error with nothing left reserved.
- [x] 1.2 Implement the hit, unpin, miss-claim, and `LOADING` wait paths (D2), plus frame blocks with precreated one-page read-only views, free masks, growth through the governor, and `growthBlocked` (D3, D4 steps 1–2). Done when `BufferManagerTest` covers:
  - a miss then a hit on one page with one file read;
  - views that reject writes and are bounded to one page;
  - growth up to the `PAGE_CACHE` share and no further;
  - a growth denial that builds no message on later misses;
  - `growthBlocked` cleared after a block release.
- [x] 1.3 Implement the second-chance clock under `frameLock` and the deterministic all-pinned failure (D4 step 3). Done when tests show:
  - a page not recently pinned is evicted before a referenced one;
  - pinned and `LOADING` frames are never chosen;
  - with every frame pinned and growth denied, the diagnostic names the page cache, its frame count, and its pinned frames;
  - resident frame bytes never exceed the share.
- [x] 1.4 Implement fills through a caller-supplied staging buffer with short-read handling (D5). Done when tests show that a short read publishes nothing (the word is back to `EVICTED` and the frame is free), that a waiter on that load fails or retries deterministically, and that a waiter past `memoryWaitTimeout` fails with a diagnostic naming the page.
- [x] 1.5 Add a concurrency stress test: several threads pin and unpin overlapping pages on a cache smaller than the working set while another thread calls `evict`. Done when every pinned view's bytes always equal the file page, each page is read at most once per residency, and the final status reports zero pins with the cache's `PAGE_CACHE` bytes equal to its block count × 256 KiB plus the state array.

## 2. Budget eviction, status, and close

- [x] 2.1 Implement `MemoryEvictor.evict` with a non-waiting `tryLock`, highest-block-first release of fully free blocks, and an exact released-bytes result (D6). Done when `BufferManagerTest` shows the reported bytes equal the drop in `PAGE_CACHE` current bytes, that a block with one pinned frame is not released while its other pages become free, and that a busy `frameLock` makes `evict` return 0 without waiting.
- [x] 2.2 Add `PageCacheStatus` and `BufferManager.status()` (D8). Done when a test with two threads holding pins reports their summed pinned frames and outstanding pins, and taking a snapshot during the stress test of 1.5 never blocks a pin.
- [x] 2.3 Implement idempotent `close()` with pin rejection, full release, and the deferred release plus leak report for pinned blocks (D8). Done when tests cover a clean close with zero `PAGE_CACHE` bytes, close with an outstanding pin (leak report with the pin count, bytes kept on the holder until the last unpin, then released), and a pin after close being rejected.

## 3. Worker-local pins and the scan paths

- [x] 3.1 Replace `PageFrames` with worker-local `PagePins` over a `BufferManager` (local table, capacity rule, one shared pin per page per window, `endWindow()`, staging buffer from the query governor) and rename the type in `Column` and `CsrGroup` (D7). Done when `PageFramesTest` becomes `PagePinsTest` covering:
  - a local re-pin without a shared CAS (the shared pin count stays 1);
  - `endWindow()` returning the shared pins to zero;
  - capacity overflow giving up locally unpinned entries first;
  - the all-locally-pinned failure.
- [x] 3.2 Thread `BufferManager` through `NodeTable`, `RelTable`, `RelTableData`, `RelGroup`, `CsrGroup`, and the scan states, and call `endWindow()` in a `finally` at the end of `NodeTableScanState.next`, `RelTableScanState.next`, the degree and count helpers, and CSR re-initialization. Update the storage test fixtures to build a `BufferManager` over a test `MemoryManager`. Done when every existing storage test passes, including the stage-07, stage-09, and stage-10 golden fixture tests with unchanged expected outputs, and `PageFileTest` file-hash checks.
- [x] 3.3 Delete `PageFrames.transientFrames` and have `CsrGroup.validateTerminalOffset` use a one-entry `PagePins` over the database's cache. Remove the `PageFrames.java` entry from `StandaloneGovernorArchitectureTest` and its class Javadoc. Done when the architecture test passes with an allowlist holding only `MemoryGovernor.java`, and its planted-site test is updated to fail on any `PageFrames` or `PagePins` site.
- [x] 3.4 Move per-scan resident and high-water frame counts out of `ScanMetrics` into `PageCacheStatus`, and update `ScanCopyAccountingTest`, `StorageReadPathContractTest`, and the scan tests that asserted them (D8). Done when the cold-start counter stability test passes for a single scan, as do the one-miss, one-hit-per-window tests.
- [x] 3.5 Add pin-balance tests: a scan, an expansion, and a degree read failing with a format error after pinning, and a cancelled multi-worker query. Done when all four end with zero outstanding pins in the cache status and the original failure or cancellation outcome is unchanged.
- [x] 3.6 Extend `ScanAllocationBudgetTest` with a warm-cache case over a managed `MemoryManager`. Done when warmed node-scan and CSR-expansion batches over resident pages show zero budget reservations and releases and per-batch `ThreadMXBean` allocation within the existing `SCAN_STATE_BUDGET_BYTES` bounds, and the existing cases pass unchanged.

## 4. Database wiring

- [x] 4.1 Create the `BufferManager` in `Database.open` after `PageFile.open`, register it as the `PAGE_CACHE` evictor, and pass it to table opens. On open failure, release it before the budget closes. In `Database.close()`, close it after the workers and indexes and before the derived governor and the manager (D1, D8). Done when `ReadOnlyApiTest` cases show:
  - a clean close with zero `PAGE_CACHE` bytes after several queries;
  - an open failure leaving the manager with no holders;
  - an outstanding pin at close yielding a leak naming `page cache`, `PAGE_CACHE`, and the bytes.
- [x] 4.2 Add database-level cache behavior tests in `main`. Done when tests show:
  - a second query over the same table issues no file read for resident pages and returns identical rows;
  - a multi-worker scan keeps each overlapping page in one frame;
  - with a small explicit budget, an `EXECUTION` reservation that does not fit evicts unpinned cache frames and succeeds without waiting, with `PAGE_CACHE` eviction count and evicted bytes increased;
  - evicted pages reload and decode identical values.
- [x] 4.3 Add a concurrent-queries test: several connections run the node-scan, CSR-expansion, and index fixture queries concurrently under a small `PAGE_CACHE` share. Done when every result equals the result of the same query run alone, the file hash equals its manifest value, and the cache reports zero pins after all results close.

## 5. Metadata and measurement

- [x] 5.1 Update the `supportedScope` texts of `MemoryManager` and `MemoryEvictor` in the support-matrix source to name the page cache as the `PAGE_CACHE` consumer, and regenerate `support-matrix.json` and `build-manifest.json` with the project's generator. Done when the support-matrix consistency tests pass and no entry changes status.
- [x] 5.2 Add a warm shared-cache case to `StorageReadBenchmark` and run it with the `smoke` preset and the GC profiler, before and after the change, over the same fixture. Record time/op, alloc/op, and the exact scope in `measurements.md` in this change directory. Done when the file exists, states that it is a smoke result rather than a full benchmark, and shows that the warm case adds no alloc/op over the baseline (the remaining per-batch write-view shells are pre-existing and within `SCAN_STATE_BUDGET_BYTES`).

## 6. Integration gates

- [x] 6.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Done when all three pass.

## Workflow follow-up

- Verify the change with `/openspec-verify-change`, then archive it, syncing the `storage/page-access` and `common/memory-manager` deltas.
- The maintainer commits from the host; confirm with `git status --porcelain` that nothing belonging to the change is untracked, and that the committed tree builds on its own.
