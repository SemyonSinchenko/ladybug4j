# Tasks

## 1. Pools, manager core, and admission

- [x] 1.1 Add `MemoryPool` (`PAGE_CACHE`, `EXECUTION`, `CLIENT_RESULTS`, `DERIVED`, with explicit stable codes and `evictable()` as a switch expression with no `default`) and the `MemoryManager` constructor. The constructor takes the budget and computes the pool shares from the `Limits` percentages with checked arithmetic (D1, D10). Done when a `MemoryManagerTest` case shows that a 1000 MiB budget yields shares of 400/400/100/100 MiB, that a non-positive budget is rejected, and that `ExhaustiveSwitchArchitectureTest` passes.
- [x] 1.2 Implement `Holder`, lock-free admission on the `total` and per-pool atomics, per-pool high-water marks, and release (D2, D3). Done when unit tests cover:
  - per-pool accounting and high-water;
  - an evictable pool denied at its share while the budget is free;
  - a `PAGE_CACHE` denial that leaves the other pools unchanged;
  - an `EXECUTION` reservation above its share;
  - a concurrent stress test whose sampled total never exceeds the budget.
- [x] 1.3 Add `MemoryEvictor` registration and the evict-then-retry step for the non-evictable pools, evicting `PAGE_CACHE` before `DERIVED`, with per-pool eviction counters (D7). Done when tests with a test evictor show:
  - eviction of the shortfall;
  - pinned bytes never released;
  - the eviction order;
  - eviction count and evicted bytes in the status.
- [x] 1.4 Add the bounded polling wait with deadline and cancellation flag, `MemoryBudgetExceededException` with its failure-path-only message, and wait and denial counters (D5, D8). Done when tests show:
  - a waiting reservation that succeeds after a release from another thread;
  - a 200 ms timeout failing in [200 ms, 5 s) with the total unchanged;
  - a cancelled wait ending within one poll interval;
  - a message naming the pool, requested bytes, budget, free bytes, waited time, and holders;
  - release completing while waiters exist, with no lock taken (code inspection, plus a test that releases from a thread while another waits).
- [x] 1.5 Add `MemoryStatus`, `PoolStatus`, `HolderStatus`, and `MemoryManager.status()`, plus `close()`, which rejects new reservations, still accepts releases, and returns the holders that still hold bytes (D8). Done when tests cover a status snapshot taken during concurrent reservations, rejection after close, and a late release after close.

## 2. Governor and worker credit under the manager

- [x] 2.1 Make `MemoryGovernor` a child: a holder in a named pool, two-step admission (query limit, then manager) with rollback, releases forwarded to the manager, `cancelWaits()`, and `close()` (D4, D8). Done when `MemoryGovernorTest` adds three cases: a query-limit denial that leaves the budget unchanged, a budget denial that leaves the governor unchanged, and result-shaped bytes that stay on the holder after the governor closes until they are released. All existing `MemoryGovernorTest`, `MemoryScopeTest`, `MemoryOwnerRaceTest`, and `SegmentLifetimeModeEquivalenceTest` cases must pass unchanged.
- [x] 2.2 Implement the minimum execution floor: a waiting reservation of `min(effectiveQueryLimit, workers × WORKER_CREDIT_CHUNK_BYTES)` taken at governor creation, consumed before manager calls, and returned by `close()` (D6). Done when tests show that a started query's allocations up to its floor succeed while another holder fills the budget, that admission waits and then succeeds after a release, and that admission times out with nothing left reserved.
- [x] 2.3 Change `WorkerMemoryCredit` refill so that a refill denied by the manager returns the worker's credit and takes the waiting path for the exact request, while a refill denied by the query limit keeps today's immediate denial (D4). Done when the existing "denial after reclaiming own credit" tests pass, and a new case shows two queries' unused credit counted in both their governors and `EXECUTION`, and returned to both on close.
- [x] 2.4 Keep the `new MemoryGovernor(limit, metrics)` constructor as a standalone root over a private manager. Add an architecture test that forbids standalone governors in `src/main`, except `PageFrames.transientFrames` (D9). Done when the test fails on a planted extra site and passes on the tree.
- [x] 2.5 Add a steady-state allocation-budget test: a warmed pooled scan loop under a managed governor makes zero manager reservations across many batches, and its `ThreadMXBean` per-batch allocation equals the existing budget. Done when the test passes, together with the existing `PooledScanAllocationBudgetTest` and `ResultSetPoolAllocationBudgetTest`.

## 3. Database, connection, and storage wiring

- [ ] 3.1 Add `memoryBudgetBytes` and `memoryWaitTimeout` to `DatabaseOptions` with validation, resolve the default budget from `OperatingSystemMXBean.getTotalMemorySize()`, and compute the effective per-query limit (D10). Done when `ReadOnlyApiTest` cases cover the default formula (against the same MXBean value), an explicit 256 MiB budget with a 4 GiB query limit, and rejection of a zero or negative budget before any file opens.
- [x] 3.2 Create the `MemoryManager` in `Database.open`, and replace the database-level governor with a `DERIVED` child named `database derived` that is used by `IndexStore` and `PlannerStatisticsCollector`. Release everything on open failure. Done when the storage index tests pass, `IndexRebuildTest` gains a case where a rebuild above the `DERIVED` share takes the `SCAN` fallback with its reason reported, and an open-failure test leaves the manager with no holders.
- [x] 3.3 Create each query governor in `Connection.executeExclusive` as an `EXECUTION` child named `query <executionId>`, with the floor taken before `QueryProcessor.execute`. Wire `ExecutionContext.cancel()` and the first-failure path to `cancelWaits()`, and close the governor after the query scope (D4, D6, D8). Done when `PipelineExecutionTest` and `ReadOnlyApiTest` pass, a test shows that a denied admission runs no operator, and a test cancels a query that is waiting for memory and gets the cancellation outcome.
- [x] 3.4 Change the `RelTable.count(...)` helpers to take the caller's `MemoryGovernor`, delete `BOUNDARY_HELPER_LIMIT_BYTES`, and update the callers in the storage tests (D9). Done when the CSR and statistics storage tests pass and `git grep BOUNDARY_HELPER_LIMIT_BYTES` finds nothing.
- [x] 3.5 Add `Database.memoryStatus()`. On `Database.close()`, close the derived governor and the manager after the existing steps, and raise `MemoryBudgetLeakException` for the remaining holders, suppressed under any earlier failure (D8). Done when tests cover:
  - a clean close with zero pools;
  - an unclosed result reported by holder, pool, and bytes after the file and workers are released;
  - a late result close that succeeds;
  - a reservation against the closed database that is rejected;
  - status after a query and after a timed-out reservation, as in the spec scenarios.
- [x] 3.6 Add a concurrency test: several connections of one database run queries whose combined demand exceeds a small explicit budget, while a sampler checks that the total never exceeds the budget. Done when every query either completes or fails with `MemoryBudgetExceededException`, and all pools return to zero after the results close. Also add a two-database independence case.
- [x] 3.7 Fix every existing test that leaves a `QueryResult` open across `Database.close()` by closing the result; do not weaken the leak report. Done when `timeout 600s ./gradlew :main:test --no-daemon` passes.

## 4. Registry, matrix, and measurement

- [x] 4.1 Register `MemoryManager`, `MemoryPool`, `MemoryEvictor`, `MemoryStatus`, `MemoryBudgetExceededException`, and `MemoryBudgetLeakException` in `CommonContracts`, update the `MemoryGovernor` row scope, and update the architecture map. Done when the `CommonContractsTest`, `SupportRegistryTest`, `ArchitectureMapTest`, and `OwnershipMetadataTest` suites pass.
- [x] 4.2 Regenerate `support-matrix.json` with `timeout 300s ./gradlew :main:writeSupportMatrix --no-daemon`, and regenerate `build-manifest.json` with `./gradlew generateBuildManifest`. Done when the byte-for-byte matrix check and the stale-manifest check pass.
- [x] 4.3 Add a `managedCredit` case to `GovernorAdmissionBenchmark` and run it with `timeout 600s ./gradlew jmh -Ppreset=smoke -Pinclude=GovernorAdmission --no-daemon`, with the GC profiler. Done when time and allocation per operation for `compareAndSet`, `credit`, and `managedCredit` are recorded with their exact scope (smoke only; machine, JDK, and parameters) in `openspec/changes/31-add-database-memory-manager/measurements.md`.

## 5. Integration gates

- [x] 5.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, `git diff --check`, and `timeout 30s openspec validate 31-add-database-memory-manager --strict`. Done when all of them pass and the results are recorded in `measurements.md`.
- [x] 5.2 Run `git status --porcelain`. Done when the list of new files is reported to the maintainer for the host-side commit: the manager classes, the tests, the architecture test, `measurements.md`, `support-matrix.json`, and `build-manifest.json`.

## Workflow follow-up

- The maintainer commits from the host, and confirms that the committed tree builds and passes on its own.
- Archive the change with `/openspec-archive-change`, which syncs `common/memory-manager` and the `common/vector-memory` delta into the main specs.
