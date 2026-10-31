# Proposal

Depends on: 45-add-order-by-and-top-k.

## Why

Several tests fail intermittently on the committed baseline, mostly under the load of a
full `./gradlew check`. Some of them pin cancellation, scheduler-close and budget
behavior, which change 46 (early stop) builds on directly and which long-running queries
depend on. A gate that is green only on a rerun cannot tell a regression from noise, so
the root causes must be found before more concurrent behavior is added.

Known intermittent failures:
- `processor` `PipelineRuntimeTest.closingTheSchedulerCancelsQueuedWorkerJobs`: reports
  `LBJ-processor-execution-failed` instead of `LBJ-processor-execution-cancelled`.
- `common` `QueryCancellationHarnessTest`: the rollback-window assertion.
- `main` `InterruptSafeDatabaseTest`: a cancel race.
- `main` `DatabaseMemoryTest.concurrentQueriesNeverExceedTheBudget`.
- `storage` `IndexEvictionStressTest`: the eviction-thrash assertion.
- `storage` `RebuiltIndexAllocationTest`: about 32 bytes per iteration over budget.
- `processor` `HashJoinTest.aListGroupBuildAllocatesOnlyAtChunkAndListStoreGrowth`:
  about 4.5 KB against a 3 KB budget, also when run alone.

## What Changes

- For each test above, establish the root cause and record it in `design.md`. It is
  one of:
  - a product race, which is fixed in the product;
  - a test that asserts an ordering the contract does not promise, which is fixed in
    the test without weakening the contract it checks;
  - allocation-measurement noise, which is fixed by measuring steady state (warm-up,
    more iterations, per-iteration median) rather than by raising the budget.
- Cancellation and failure classification follow one documented rule: a task that
  observes cancellation before failing reports `CANCELLED`. A scenario pins it.
- A repeat runner (a Gradle property selecting a test class and a repeat count, with a
  `make` target) reruns a test class N times under parallel load. Each fixed test must
  pass 50 consecutive repeats.

## Non-goals

New cancellation features; early stop (change 46).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/pipeline-runtime`: the classification of cancellation versus failure,
  including a scheduler that rejects a worker because it is closing.
- `project/baseline`: the repeat runner and steady-state allocation measurement.
- `common/memory-manager`: a reservation waiting for budget also takes memory that its
  own query returns to its minimum during the wait.
- `storage/indexes`: a lookup that rebuilds an evicted index cannot lose it to a
  concurrent eviction before pinning it.

## Impact

`processor`, `common`, `storage` and `main` tests, plus product fixes where a race is
found. No support-matrix entry changes status.
