# Tasks

## 0. Baseline measurement

- [x] 0.1 Before any code change, add `rebuiltPrimaryLookupInt64` and `rebuiltPrimaryLookupString` cases to `StorageReadBenchmark` (a warm rebuilt `_PK` index, many lookups through one read context), and run them with the `smoke` preset and the GC profiler. Done when time/op, alloc/op, and the exact scope are recorded under "before" in `measurements.md` in this change directory.

## 1. Budget primitives in `common.memory`

- [x] 1.1 Make `MemoryManager.Holder` name and pool volatile, and add `MemoryManager.moveToPool(holder, pool, name)` (D7). It accepts only a closed `EXECUTION` holder and a non-evictable target, moves the holder's bytes between pools without touching the total, raises the target's high-water mark, and reopens the holder. Done when `MemoryManagerTest` covers:
  - total unchanged across the move, with no wait, denial, or eviction counted;
  - per-pool current and high-water bytes after the move;
  - rejection of an open holder, an evictable target, or a source other than `EXECUTION`;
  - a release after the move decrementing `CLIENT_RESULTS`;
  - a moved holder with zero bytes staying listed until it is closed.
- [x] 1.2 Add the `MemoryStatus.JvmMemory` record and `JvmMemory.read(MemoryMXBean, List<MemoryPoolMXBean>)`, using `-1` for unknown, and fill it in `MemoryManager.status()` (D8). Done when tests show:
  - heap, metaspace, and code-cache figures are present on the running JVM;
  - `totalBytes()` and every pool are unaffected by them;
  - a pool list without a code-cache pool reports the code-cache figures as unknown.

## 2. Off-heap rebuilt indexes

- [x] 2.1 Rework `RebuildMemory` so that each `Allocation` holds a `ScratchBuffers` owner, one lease, and its segment, inside a per-index root scope `rebuilt index <name>` that is not a child of the store scope. Move `LongStore`, `IntStore`, and `ByteStore` to segments with unchanged growth and release-after-copy (D1). Done when the `RebuildMemory` unit tests cover growth, release order, a denied growth publishing nothing, and close releasing every byte and closing the scope with no leak.
- [x] 2.2 Port `RebuiltHashIndex` and `RebuiltOrderedIndex` (slots, keys, rows, arena, merge-sort permutations) to segments, with `final` local segment copies in hot loops, and rename the `IndexSizes` limit wording to the entry limit (D1). Done when `IndexRebuildTest`, `IndexFixtureDifferentialTest`, `IndexI0AcceptanceTest`, `IndexVisibilityTest`, `IndexFullTraversalTest`, and `IndexCorruptionTest` pass with unchanged expected offsets.
- [x] 2.3 Add an allocation-budget test for warm rebuilt lookups (`INT64`, `DATE`, and `STRING` primary; `STRING` ordered equality and range) using `ThreadMXBean`. Add a heap-object test that rebuilds one index over 1,000 and over 100,000 rows. Done when the warm lookups allocate zero bytes beyond the documented per-context constant, and both indexes hold the same number of heap objects, with the difference visible only in `DERIVED` bytes.

## 3. Pins, eviction, and slot reset

- [x] 3.1 Add the residency word (`tryPin`, `unpin`, `tryRelease`) to rebuilt indexes, and the pinned-index array, `pin`, and `endWindow()` to `IndexReadContext` (D2, D3). Make `close()` end the window. Done when tests show:
  - one pin across several lookups and zero after `endWindow()`;
  - zero pins after closing a context that pinned two indexes, including after a failed lookup;
  - no atomic step on a re-pin (the pin count stays 1);
  - a read on a released index failing with `IllegalStateException`.
- [x] 3.2 Make read contexts take the caller's governor (`IndexStore.newReadContext(MemoryGovernor)`, `NodeTable.newIndexReadContext(MemoryGovernor)`), remove the no-argument overloads, and update every storage test caller (D3). Done when the storage index tests pass, and a test shows context scratch charged to the passed governor and not to the store's.
- [x] 3.3 Implement `IndexStore` as a `MemoryEvictor` for `DERIVED`: a closed-store early return, the LRU snapshot by `lastPinnedNanos`, `tryLock`, `tryRelease`, and the exact released sum (D4). Implement the slot reset with `withEvicted`, and the `evictions` and `rebuilds` metrics (D5). Make store lookups retry `get()` at most twice after a lost pin. Done when `IndexEvictionTest` covers:
  - reported bytes equal to the governor's release;
  - a pinned index never released;
  - a busy `loadLock` making `evict` return 0 without waiting;
  - native slots untouched;
  - descriptor `SCAN` with the eviction reason between eviction and the next lookup;
  - the next lookup returning the same offsets with `REBUILT`, 1 eviction, and 2 rebuilds;
  - the file hash unchanged.
- [x] 3.4 Implement self-eviction before a first-use denial: `evictIdle(excludingSlot, estimate)` and one retry, while an entry-limit denial still goes straight to `SCAN` (D6). Done when tests show that an idle index is replaced by a new rebuild while `DERIVED` current bytes never exceed the share, and that with every resident index pinned the new rebuild ends in `SCAN` with the denial reason and nothing reserved.
- [x] 3.5 Make store close use `tryRelease`. An index still pinned at close keeps its bytes on the holder until its last unpin (D2). Done when tests cover a clean close with zero store-holder bytes, and a close with a live pin whose bytes are released by the later `endWindow()`.
- [x] 3.6 Add a concurrency stress test: several threads perform lookups through their own contexts with per-batch windows while another thread calls `evict` in a loop. Done when every lookup returns the reference offset, no read touches a released index, and the final state shows zero pins and `DERIVED` bytes equal to the sum of the resident indexes.

## 4. Database and result wiring

- [x] 4.1 In `Database.open`, create the `rebuilt indexes` and `planner statistics` `DERIVED` governors, remove `database derived`, pass the first to `IndexStore.open`, and register the store as the `DERIVED` evictor. On open failure and in `close()`, close both governors after the index store and before the manager (D4). Make `PrimaryKeyScanNodeTable` pass `worker.governor()` and call `endWindow()` in a `finally` at the end of `next()`. Done when `DatabaseMemoryTest` and `ReadOnlyApiTest` show:
  - the rebuild bytes under `rebuilt indexes`;
  - query lookup scratch under the query holder;
  - a clean close with zero `DERIVED` bytes;
  - an open failure leaving no holders.
- [x] 4.2 Add database-level eviction tests with a small explicit budget. Done when an `EXECUTION` reservation that does not fit after page-cache eviction evicts an unpinned rebuilt index and succeeds without waiting, with `DERIVED` eviction count and evicted bytes increased, and a following primary-key query returns the same rows and profiles `REBUILT`.
- [x] 4.3 Add `CollectedTable.retainedBytes()`, and in `Connection.executeExclusive` close the governor, then call `moveToPool(holder, CLIENT_RESULTS, "result <executionId>")` after checking that the holder's bytes equal the retained bytes, then call `database.governorClosed()`. Make `QueryResult` own the holder and close it after the rows (D7). Done when tests show:
  - a returned result readable after query cleanup, with `EXECUTION` back to its pre-query value and the bytes under `result <id>` in `CLIENT_RESULTS`;
  - two open results listed separately, summing to the pool;
  - a failed or cancelled query creating no result holder;
  - closing a result removing its holder and bytes;
  - a byte mismatch (forced in a test) failing deterministically with the rows closed.
- [x] 4.4 Update the leak report expectations: an open result at `Database.close()` names `result <id>` and `CLIENT_RESULTS`, and a late close after database close releases its bytes. Done when the existing leak tests in `ReadOnlyApiTest`, `DatabaseMemoryTest`, and `MemoryManagerTest` pass with the new holder names, without weakening any assertion.

## 5. Metadata and measurement

- [x] 5.1 Update the `supportedScope` texts of `MemoryManager`, `MemoryEvictor`, `MemoryStatus`, the index store rebuild cache, and `QueryResult` in their support-entry sources (D9), and regenerate `support-matrix.json` and `build-manifest.json` with the project's generator. Done when the support-matrix consistency tests pass and no entry changes status.
- [x] 5.2 Rerun the task 0.1 benchmark cases with the same preset and fixture. Done when `measurements.md` records the "after" time/op and alloc/op with the exact scope, states that this is a smoke result rather than a full benchmark, and shows zero alloc/op for warm lookups.

## 6. Integration gates

- [x] 6.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Done when all three pass.

## Workflow follow-up

- Verify the change with `/openspec-verify-change`, then archive it, syncing the `common/memory-manager` and `storage/indexes` deltas.
- The maintainer commits from the host. Confirm with `git status --porcelain` that nothing belonging to the change is untracked, and that the committed tree builds on its own.
