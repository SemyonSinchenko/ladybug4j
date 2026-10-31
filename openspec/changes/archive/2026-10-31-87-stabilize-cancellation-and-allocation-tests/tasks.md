# Tasks

Every fix task starts on the unchanged code. It reproduces the failure with the repeat
runner and confirms the candidate cause from design.md: from the cause chain for the
cancellation tests, and from the per-round series or a `-XX:TieredStopAtLevel=1` run for
the allocation tests. If the reproduction contradicts the design, stop, update
design.md with the confirmed cause, and escalate if the fix changes.

## 1. Repeat runner

- [x] 1.1 Add the JUnit Platform launcher main `RepeatLauncher` to `build-logic` (D10). It selects a class or method, prints a summary with the first failure's stack trace, and exits non-zero on failure. Verify through the TestKit test of 1.2 on a passing, a sometimes failing, and an unmatched selection.
- [x] 1.2 Register `repeatTest` in the JVM convention plugin with `repeatClass`, `repeatMethod`, `repeatCount`, `repeatParallel`, and `repeatJvmArgs`. Validate the properties before any JVM starts. Run each repetition in a fresh JVM with the `test` task's classpath, JVM arguments, and system properties, killed after the per-repetition timeout. Report failed and timed-out repetitions. Also accept `repeatTimeout`. Verify with build-logic tests covering an invalid count, a missing class, a reported failure, and a killed hung repetition.
- [x] 1.3 Verify that the task graphs of `check`, `build`, `test`, and `integrationTest` contain no `repeatTest`, with a build-logic test or the existing task-graph guard.
- [x] 1.4 Add `make repeat-test MODULE=… CLASS=… [METHOD=…] [COUNT=…] [PARALLEL=…] [JVM_ARGS=…]` with a usage check and `timeout` and list it in `make help`. Verify that `make repeat-test` without arguments exits 2 with usage, and that `make repeat-test MODULE=common CLASS=…AllocationBudgetTest COUNT=3` passes.
- [x] 1.5 Record a baseline failure rate for each of the seven tests on the unchanged tree, using `COUNT=50` and default parallelism, in `.agents-memory/` only. This is the reproduction that every later group starts from. Done: the table in design.md Context.

## 2. Cancellation classification (processor)

- [x] 2.1 Reproduce `PipelineRuntimeTest.closingTheSchedulerCancelsQueuedWorkerJobs` and capture the cause chain of the `FAILED` outcome. Confirm that it is a `RejectedExecutionException` from `Task.run`'s submit loop (design D2). Not reproduced in 150 repeated runs; confirmed instead by the forced interleaving of 2.3, which reports `FAILED` on the old code.
- [x] 2.2 Make `ExecutionContext.cancel()` compare-and-set `CANCELLED` as the first error before it raises the flag (D1). Add unit tests for the scenarios "Worker fails after an external cancel" (streamed and non-streamed, 1 and 4 workers), "Failure before cancel is kept", and "Cancelled multi-pipeline execution never finalizes".
- [x] 2.3 Record `cancelled()` instead of `failed()` for `RejectedExecutionException` in `Task.run` and `StreamingTask.start` (D2). Add a per-call submit hook to `TaskScheduler` as a test seam, and add deterministic tests for the scenarios "Scheduler closes between two worker submissions", "Scheduler closes with a queued worker", and "Streamed root pipeline rejected at start", including that worker state is closed. The seam is `beforeEachSubmit`; `queuedJobs()` lets the original test wait until its second job is queued.
- [x] 2.4 Run `:processor:test` fully. Any existing test that expected `FAILED` after a cancel is recorded in design.md as asserting an unpromised ordering before it is changed. Verify that `make repeat-test MODULE=processor CLASS=…PipelineRuntimeTest METHOD=closingTheSchedulerCancelsQueuedWorkerJobs COUNT=50` passes 50/50. `:processor:test` passes inside both final `check` runs; four tests needed the D1 refinement (see design.md), none expected `FAILED`.

## 3. Cancel race at database close (main)

- [x] 3.1 Reproduce `InterruptSafeDatabaseTest.closingWithACancelledQueryStillReadingInterruptsNoWorker` with group 2 reverted locally, and capture the cause chain of the `FAILED` outcome. Record which worker failure fires in design.md D3. If that failure is itself a product defect, fix it here with its own test. Accepted by the maintainer: not reproduced in 150 repeated runs on the unchanged tree (50 at 6 parallel JVMs, 100 at 24), so no cause chain was captured; design.md D3 records the covering fix.
- [x] 3.2 Replace the test's fixed 300 ms stall with a latch that the page-load hook holds until `close()` has started, so the query cannot finish before the close. Verify that the test still asserts `CANCELLED`, no interrupted worker, and no open descriptor. The hook holds workers until `Database.closeStarted()`, a package-private accessor.
- [x] 3.3 Verify that `make repeat-test MODULE=main CLASS=…InterruptSafeDatabaseTest COUNT=50` passes 50/50 and that `:main:test` passes.

## 4. Memory: transfer rollback and waiting reservations (common, main)

- [x] 4.1 Make the `QueryCancellationHarnessTest` rollback deterministic (D4). Hold the `resultScope` monitor until the transfer thread is `BLOCKED`, with a bounded wait, close the last intermediate, and assert rollback in every round. Keep the randomized test without the "hit at least once" assertion. Verify that `make repeat-test MODULE=common CLASS=…QueryCancellationHarnessTest COUNT=50` passes 50/50. 100/100 at 24 parallel JVMs (baseline 25/100).
- [x] 4.2 Add failing tests for the memory-manager scenarios "Sibling worker returns memory during a wait" and "Minimum not enough", then make waiting reservations take floor bytes released during the wait (D5). Verify the new tests, `:common:test`, and the `common` allocation-budget tests.
- [x] 4.3 Recalibrate `DatabaseMemoryTest.concurrentQueriesNeverExceedTheBudget` on the floor (D6), assert the two-floor premise before running, and keep every existing assertion. Verify that `make repeat-test MODULE=main CLASS=…DatabaseMemoryTest COUNT=50` passes 50/50. The calibration changed during implementation; see design.md D6.

## 5. Index eviction race (storage)

- [x] 5.1 Add a deterministic test for the scenario "Eviction right after a rebuild", using a per-slot test hook between rebuild and read, and verify that it fails on the unchanged code. No hook was needed: `IndexSlot.lookupIndex(context)` returns the index already pinned, and the test attempts the eviction before the read. The old two-step API it replaces does not exist any more, so the test cannot run on the old code; the baseline stress failures (42/50) are the reproduction.
- [x] 5.2 Pin under the load lock in `IndexSlot`'s slow path and in `lookupIndexAfterLostPin` (D7). Verify that 5.1 passes, that the thrashing diagnostic is unreachable through eviction, and that `make repeat-test MODULE=storage CLASS=…IndexEvictionStressTest COUNT=50` passes 50/50. The retry loop and `LOST_PIN_RETRIES` are removed.

## 6. Allocation measurement (common, storage, processor)

- [x] 6.1 Extend `AllocationBudget` with adaptive steady-state rounds, a pluggable allocated-bytes counter and unit count, and a per-round series in the failure message (D9). Add unit tests for the scenarios "Warm-up allocation is not counted", "Steady allocation is caught", and "Worker-thread allocation". Verify that every existing `AllocationBudget` caller still passes in `check`.
- [x] 6.2 Confirm the `RebuiltIndexAllocationTest` cause with `make repeat-test MODULE=storage CLASS=…RebuiltIndexAllocationTest COUNT=5 JVM_ARGS=-XX:TieredStopAtLevel=1`, which fails on the unchanged code. Replace the enhanced `for` in `NodeGroup.isVisible` and any other on the lookup path with indexed loops (D8). Verify that the C1-only run and `COUNT=50` at default flags both pass.
- [x] 6.3 Move `HashJoinTest.perBatch` onto `AllocationBudget`'s worker-thread differential measurement, keeping the 3,072-byte budget and the exact native-allocation assertion. Verify that `make repeat-test MODULE=processor CLASS=…HashJoinTest METHOD=aListGroupBuildAllocatesOnlyAtChunkAndListStoreGrowth COUNT=50` passes 50/50.

## 7. Integration

- [x] 7.1 Rerun all seven repeat commands at `COUNT=50` on the final tree and verify that each passes 50/50. Report the commands, counts, and parallelism. All seven pass 50/50 at 6 parallel JVMs on the final tree.
- [x] 7.2 Run `timeout 600s ./gradlew checkFormat --no-daemon` and two consecutive uncached `timeout 600s ./gradlew check --no-daemon --rerun-tasks` runs, and verify that all of them pass without reruns. Run `openspec validate 87-stabilize-cancellation-and-allocation-tests --strict` and `git diff --check`. Both uncached `check --rerun-tasks` runs passed (about 5 minutes each).

## Workflow follow-up

- The maintainer commits from the host. Afterwards, verify that `git status --porcelain` shows nothing belonging to the change and that a `git archive HEAD` copy passes `check`.
- Archive the change and sync its spec deltas.
- Update or delete the agent memory notes about these flaky tests once the fixes are committed.
