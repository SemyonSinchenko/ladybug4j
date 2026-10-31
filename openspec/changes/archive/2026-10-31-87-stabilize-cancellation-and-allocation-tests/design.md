# Design

## Context

See proposal.md for the list of intermittent tests and the three allowed kinds of root
cause. The candidate causes came from reading the code at `6e16ff2`. Task group 1 built
the repeat runner first, and each cause below was then confirmed on an unchanged copy of
that tree, or its confirmation is stated as missing.

Baseline on the unchanged tree, with the repeat runner on the 12-core dev container
(fresh JVM per repetition):

| Test | 50 runs, 6 parallel | 100 runs, 24 parallel |
| --- | --- | --- |
| `PipelineRuntimeTest.closingTheSchedulerCancelsQueuedWorkerJobs` | 50/50 | 100/100 |
| `QueryCancellationHarnessTest` | 50/50 | 25/100 |
| `InterruptSafeDatabaseTest` | 50/50 | 100/100 (method) |
| `DatabaseMemoryTest` | 11/50 | not run |
| `IndexEvictionStressTest` | 8/50 | not run |
| `RebuiltIndexAllocationTest` | 49/50 (32 B per lookup) | not run |
| `HashJoinTest.aListGroupBuild…` | 38/50 (up to 7,665 B per batch) | not run |

The two cancellation-classification failures did not reproduce under repeated runs of
their own class. They were seen only under a full `check`, where other modules' tests
load the machine. D2's cause is confirmed by a deterministic test instead; D3's is not
confirmed (see there).

Relevant current code:
- Classification: `QueryExecutionException.failed()` maps a failure to `CANCELLED` only
  when a `java.util.concurrent.CancellationException` is in its cause chain.
  `ExecutionContext.recordFailure` keeps the first error by compare-and-set.
  `ExecutionContext.cancel()` raises the flag and runs the cancel hook, but records no
  error.
- Scheduler rejection: `Task.run` wraps a `RejectedExecutionException` from
  `scheduler.submit` as `failed()`. `StreamingTask.start` does the same, while
  `StreamingTask.resume` already records `cancelled()`.
- Memory: `MemoryGovernor.reserveFromBudget` calls `takeFloor` once and then waits in
  `MemoryManager.reserve` for the rest. `releaseToBudget` refills the floor first.
- Index eviction: `IndexSlot.get()` / `lookupIndexAfterLostPin()` publish the loaded
  index and release the load lock. Only after that does `IndexStore.pinnedIndex` pin it.
  `IndexSlot.tryEvict()` needs only `tryLock` and a CAS from 0 to −1 on the pin count.
  After `LOST_PIN_RETRIES = 2` the store throws "the DERIVED budget is thrashing".
- Allocation: the shared `AllocationBudget` (`common` testFixtures) does a fixed 20,000
  warm-up calls, then measures 5 rounds of 2,000 calls on the current thread and takes
  the minimum. `HashJoinTest.perBatch` uses its own helper instead: 5 warm-up runs and
  a single measured (few, many) difference over worker threads.
- Build: `org.gradle.parallel=true` and one test fork per module. There is no JUnit
  parallelism and no existing repeat or selection property.

## Goals / Non-Goals

**Goals:**
- Give each of the seven tests a confirmed root cause and a fix of the kind named in
  the proposal. Then show 50 consecutive passes with the repeat runner.
- Make the cancellation-versus-failure rule a single compare-and-set on the first error
  rather than something callers infer.

**Non-Goals:**
- Fairness or a progress guarantee between concurrent queries in the memory manager.
  The spec only requires "completes or fails with the managed memory error".
- Making all allocation tests run in a dedicated JVM or with
  `-XX:-BackgroundCompilation`. That is considered below and rejected for now.
- Changing any budget number or timeout default. `LOST_PIN_RETRIES` and its "thrashing"
  diagnostic disappear (D7), because no lookup can fail through eviction any more.

## Decisions

### D1. Cancellation is recorded as the first error when requested

`ExecutionContext.cancel()` compare-and-sets
`QueryExecutionException.cancelled(NO_OPERATOR, runningPipeline)` into `firstError`
*before* it raises the flag, and then runs the hook as before. `Task.run` and
`StreamingTask.start` set `runningPipeline` through `pipelineStarting(id)`. Before any
pipeline starts it is `NO_PIPELINE` (−1), a new constant whose message omits the
pipeline. Every later non-cancellation `recordFailure` loses the compare-and-set, so
the hook, `Task.run`, `StreamingTask`, and `ResultHandOff` all read a cancellation.

One refinement keeps the existing diagnostics: when an operator observes the flag and
records its own `CANCELLED` (with its operator and pipeline), that record replaces the
generic request. It uses a compare-and-set against the request instance, published
before the request's own compare-and-set. Without it, the existing order-by, distinct,
and aggregate cancellation tests lose the operator and pipeline that observed the
cancellation. Those tests prove, for example, that the radix sort checks the flag.
Only a `CANCELLED` record can replace the request, so the classification rule holds. A timeout is recorded
through `recordFailure` as today, so whichever of cancel, timeout, or failure comes
first wins. This is the "Cancellation outranks later failures" requirement.

This also closes a second gap, confirmed by a test that fails on the old code: when a
cancel arrived and the workers of a non-streamed pipeline stopped without recording
anything, `Task.run` saw no first error and went on to finalize the pipeline and start
the next one.

The early-close path (`ResultStream.close` → `context.cancel()`) now records
`CANCELLED` as well, as "Closing a stream early" requires. One caller relied on the old
gap: the query profiler (`benchmark` `QueryProfiler`) ran each query as
`query(...).close()` without reading it. That cancels the execution, yet the old code
finalized the pipeline and reported the query as succeeded, with its full row count, in
the query's JFR event. `QueryProfilerTest` caught this. The profiler now reads every
batch to the end, which also profiles the consumer's share of the query. `benchmark`'s
main source set therefore depends on `:processor` (it is outside the runtime
dependency-edge table).

Alternatives:
- Upgrade any failure to `CANCELLED` inside `recordFailure` when the flag is already
  set. Rejected: the flag is also raised by `recordFailure` itself for a genuine first
  failure, so the flag cannot tell a cancel from a failure. It also adds a second
  classification point.
- Teach `QueryExecutionException.failed()` to recognize more exception types.
  Rejected as the main fix because it is a heuristic over cause chains. D2 adds only
  the one case that is a cancellation by contract.

### D2. Rejection by a closing scheduler is cancellation

`Task.run` and `StreamingTask.start` record
`QueryExecutionException.cancelled(NO_OPERATOR, pipeline.id())` on
`RejectedExecutionException`, matching `StreamingTask.resume`. The contract already
calls scheduler shutdown at database close a cancellation ("Cooperative cancellation
without thread interrupts"). Candidate root cause of
`PipelineRuntimeTest.closingTheSchedulerCancelsQueuedWorkerJobs` (product race): the
coordinator submits worker 0, worker 0 starts and stalls, and the test closes the
scheduler before the coordinator submits worker 1. Worker 1's rejection is then
recorded as `FAILED`. The test's comment assumes the second job is always queued, which
nothing guarantees. After D2 both orderings yield `CANCELLED`. Confirmation: the
interleaving did not reproduce in 150 repeated runs (see Context). A new deterministic
test forces it through `TaskScheduler.beforeEachSubmit`, a package-private per-instance
seam, which closes the scheduler at the second submission. That test fails with
`FAILED` on the old code. A package-private `TaskScheduler.queuedJobs()` lets the
original test wait until the second job really is queued before it closes the scheduler,
so it now checks the queued case it names.

### D3. `InterruptSafeDatabaseTest` is confirmed before it is fixed

The test uses a single streamed pipeline. The only path found to `FAILED` is the D1 gap:
`Database.close()` calls `cancel()`, and a worker records a non-cancellation failure
before the closing thread's hook fails the hand-off with `CANCELLED`. Which worker
failure fires is **not confirmed**. The failure did not reproduce in 150 repeated runs
on the unchanged tree (50 at 6 parallel JVMs, 100 at 24), so no cause chain could be
captured. It was seen once under an uncached full `check`. D1 makes any failure
recorded after the cancel lose to it, which covers every candidate: the worker
catch-all, a cleanup failure, or a page-wait or frame-lock timeout. The
`PipelineRuntimeTest` scenario tests pin that rule. If the failure recurs after this
change, it is a failure recorded *before* the cancel, and needs its own investigation.

A separate test-ordering issue: if the query finished before `close()` (the test thread
descheduled for longer than the 300 ms stall), the outcome would be `null`, not
`FAILED`. The page-load hook now stalls each worker until close has started (a
package-private `Database.closeStarted()`, bounded at 10 s), not for a fixed 300 ms.

### D4. `QueryCancellationHarnessTest`: force the rollback window

Root cause (test relies on chance): the rollback runs only if the last intermediate
owner is closed after `MemoryScope.transferToResult` snapshots the owners and before
its retain. That window is about eight retains long, and the test polls for it with
`Thread.yield()` while contending for the same `resultScope` lock. Under load it can
miss the window in all 30 rounds. The product is correct in every interleaving; each
round already checks the invariants.

Fix: hold the `resultScope` monitor from the test, which is in the same package, until
the transfer thread is `BLOCKED` at its first `register`. That point is after the
snapshot. Then close the last intermediate and release the monitor. Every round then
exercises rollback, and the test asserts that per round. The randomized rounds stay as
a separate test for interleaving coverage, without the "hit at least once" assertion.
This needs no product seam: the test checks through `ThreadMXBean` that the transfer
thread is blocked on that very monitor. The wait is bounded at 10 s. Result: 100/100
at 24 parallel JVMs (baseline 25/100).

### D5. Waiting reservations recheck the query's minimum (product defect)

`MemoryGovernor.reserveFromBudget` waits in the manager while bytes released by a
sibling worker of the same query refill the floor, which the waiter never rechecks.
Chosen implementation: `MemoryManager.reserve(holder, bytes, LocalBytes)` takes a
`LocalBytes` source (`take`, `giveBack`), and returns the bytes it reserved from the
budget. Its wait loop takes what the source supplies on every poll before it evicts and
tries the budget for the remainder. On failure it gives every taken byte back. The
governor passes one `LocalBytes` instance over its floor, created with the governor, so
no allocation is added per reservation or per poll. The existing
`reserve(holder, bytes)` delegates with `LocalBytes.NONE`. There is one wait loop and no
new lock. This is the requirement "Waiting reservations see their query's minimum". The
sibling-release test fails on the old governor.

### D6. `DatabaseMemoryTest.concurrentQueriesNeverExceedTheBudget`: calibrate on the floor

Root cause (test calibrated on a quantity that varies by run). The budget was
`derived + 2.5·peak` with `peak` = the high-water marks of EXECUTION plus
CLIENT_RESULTS. Measured with the repeat runner:
- EXECUTION's high-water is always exactly the query's minimum (2,097,152 = 2 workers
  × 1 MiB).
- CLIENT_RESULTS's high-water varies from 266,240 to 665,600 bytes, which is 2 to 5
  batches of 133,120 bytes. It depends on how far the producer gets ahead of the
  consumer; the bound is the hand-off capacity (2 × workers) plus one batch per worker
  and the one the consumer holds, which is 7 batches.
- PAGE_CACHE's 545,112 bytes count against the budget but were not in `peak`.

The budget therefore moved with scheduling, and so did how many minimums it admitted.
Whenever two or three queries were admitted, their result batches and page frames could
exhaust what the minimums left. Every running query then waited for CLIENT_RESULTS and
was denied together, and `completed` reached 0. A first fix, calibrating on
`2·floor + 2·(peak − floor)`, failed: the peak itself is bimodal (often 2,895,872), so
the premise "no third minimum fits" broke.

Fix: `budget = derived + 2·floor − 1`. Two minimums never fit, so exactly one query runs
at a time. It has a whole minimum less one byte (2,097,151) of headroom for its result
batches (at most 7 × 133,120 = 931,840) and page frames, so it always completes. The
other connections still request concurrently, wait for admission, and are admitted or
denied with the managed error. The test asserts that one query's measured peak fits, and
keeps every other assertion: never above budget, every query completes or fails with the
managed error, at least one completes. The spec promises no progress between concurrent
queries (Non-Goals), so the test now builds a situation where progress is certain rather
than likely. Result: 50/50 at 6 parallel and 100/100 at 24 (baseline 11/50). D5 is
separate and not needed for this.

### D7. Index lookups pin under the load lock (product race)

Confirmed at baseline: 42 of 50 runs failed with "evicted 3 times during one lookup".
`IndexSlot.lookupIndex(IndexReadContext)` replaces `lookupIndex()` and
`lookupIndexAfterLostPin()`. It first pins a published index without the lock. If that
pin loses to an eviction, it takes the load lock, loads or rebuilds, and pins before
`loadLock.unlock()`. `tryEvict` needs that lock, so the locked pin cannot be lost.
`IndexStore.pinnedIndex` becomes a single call: the retry loop, `LOST_PIN_RETRIES`, and
the "thrashing" diagnostic are removed. A pin that fails under the lock throws an
internal-state `IllegalStateException` that eviction cannot cause.

The stress test keeps its evictor that evicts everything unpinned every 200 µs: 50/50
after the fix. The deterministic test needs no hook. It calls `slot.lookupIndex(context)`
on a freshly built index and on rebuilds after evictions, attempts `tryEvict()` before
the read, and asserts that nothing was released and the read returns the offset.

Alternative: raise `LOST_PIN_RETRIES`. Rejected: it only lowers the probability of
failure.

### D8. `RebuiltIndexAllocationTest`: remove the iterator from the lookup path

Confirmed root cause (product allocation hidden by escape analysis): `NodeGroup.isVisible`
iterates an `ArrayList` with an enhanced `for`, which allocates an `ArrayList$Itr` of
exactly 32 bytes whenever C2 has not compiled and inlined the path. That happens when
warm-up ends before compilation under load, or when the call site is megamorphic. Since
`AllocationBudget` reports the minimum over 5 rounds, the 32 bytes were allocated on
every call of every round. That is not one-off noise. The project rule forbids iterators
per row anyway.

Fix: use an indexed loop in `NodeGroup.isVisible`, and audit the other helpers on the
lookup path (`NodeGroupCollection.isVisible`, the visibility and key-codec paths) for
enhanced `for` over collections; no other was found. Confirmation: with
`-XX:TieredStopAtLevel=1` (C1 only, no escape analysis) the test failed in 3 of 3 runs,
at 32 bytes in every one of 50 rounds, and passes 3 of 3 after the fix. At default flags
it passes 50/50 (baseline 49/50).

### D9. Steady-state allocation measurement in `AllocationBudget`

`AllocationBudget` is extended rather than replaced:
- Adaptive warm-up and rounds. After the minimum warm-up, it keeps measuring rounds
  until one meets the budget or a cap is reached (50 rounds or 10 s), and reports the
  minimum. A body that really allocates on every call never meets the budget, so the
  check stays strict. Only "C2 has not finished yet" is removed.
- A pluggable round: `assertSteadyState(what, budget, warmupRounds, LongSupplier round)`.
  The round runs one measured round and returns bytes per unit, so a worker-thread
  measurement and a differential (few, many) measurement use the same rounds.
  `TaskScheduler.workerAllocatedBytes()` is the counter for worker threads.
  `assertAtMost` is now built on it. `bytesPerIteration`, which has no budget, keeps its
  5 fixed rounds.
- On failure, the message lists every round's per-unit value, so a falling JIT ramp can
  be told apart from flat steady-state allocation.

`HashJoinTest.perBatch` moves onto it. Candidate root cause there (measurement noise):
the warm-up covers about 2,040 build batches, which is below the C2 thresholds, and a
single measured difference decides pass or fail depending on whether compilation lands
inside the measured run; baseline failures ranged up to 7,665 bytes per batch. The
3,072-byte budget is kept. The exact native-owner counts are still asserted, from the
last measured round. Result: 50/50 (baseline 38/50). The `AllocationBudget` changes
come with their own unit tests: a body that allocates on its first 30,000 calls, past the
fixed warm-up and the old five rounds, passes budget 0; a body that allocates on every
call fails and lists its rounds; a worker-thread round is counted.

Rejected: a separate `allocation`-tagged test task with `-XX:-BackgroundCompilation`
and no parallel modules. It makes warm-up deterministic but adds a second test topology
to every module. Revisit only if D9 does not reach 50/50.

### D10. Repeat runner

Each module gets a `repeatTest` task, registered by the existing JVM convention plugin
in `build-logic`. It is not reachable from `check`, `build`, `test`, or
`integrationTest`. Properties, validated up front with a `GradleException` (the
`JmhRootPlugin` pattern):
- `-PrepeatClass=<FQN>`: required; must exist among the module's compiled test classes.
- `-PrepeatMethod=<name>`: optional.
- `-PrepeatCount=<n>`: default 50, at least 1.
- `-PrepeatParallel=<n>`: concurrent JVMs, default half the available processors, at
  least 1.
- `-PrepeatTimeout=<seconds>`: per-repetition timeout, default 600.
- `-PrepeatJvmArgs=<args>`: optional; appended to the JVM arguments.

Each repetition is a fresh JVM, so each one includes JIT warm-up. That matters for the
allocation tests, which a same-JVM loop would warm once and then pass trivially. Each
JVM uses the module's test runtime classpath, the `test` task's JVM arguments (native
access and Vector API flags), system properties, environment, and working directory.
The task reads these from the `test` task without depending on it, so repeating never
runs the module's whole suite first. Each JVM runs `RepeatLauncher`, a small Java main
in `build-logic` compiled against `junit-platform-launcher` (`compileOnly`) and put on
the fork's classpath from build-logic's own code location. Every module's test runtime
already carries the launcher, so `repeatTest` works in every module and no module gains
a dependency. The launcher selects the class or method, prints the JUnit summary and the
first failure's stack trace, and exits non-zero on failure. The task runs the JVMs with
`ProcessBuilder` from a bounded thread pool, because `ExecOperations` cannot kill a hung
JVM. Each JVM is bounded by `-PrepeatTimeout` (seconds, default 600), and on expiry it
and its descendants are killed. Logs go to `build/repeat-test/repetition-<n>.log`. The
summary lists failed and timed-out repetitions with the head of the first failure, and
the task fails if any did. Parallel JVMs provide the load. A separate load generator is
not added.

`make repeat-test MODULE=<module> CLASS=<FQN> [METHOD=<name>] [COUNT=<n>] [PARALLEL=<n>] [JVM_ARGS=<args>]`
wraps it with a usage check, following `profile-query`, under `timeout`. The launcher
main is not a test class, so the test tier inventory is unchanged. The task is verified
by a TestKit test in `build-logic` (`RepeatTestTest`) over a generated module.

Alternatives:
- `@RepeatedTest` in the tests: rejected, because it modifies the tests and runs in
  one JVM.
- A Gradle `Test` task repeated N times, or a shell loop over Gradle: rejected, because
  Gradle deduplicates the class within a task, and a loop pays Gradle startup N times
  and is an ad-hoc script.
- `junit-platform-console-standalone`: rejected as a new dependency where about 50
  lines of launcher code suffice.

## Risks / Trade-offs

- [D1 changes which error a cancelled execution reports in corner cases that some test
  relies on today] → Run `:processor:test` and `:main:test` fully after D1, and treat
  any test expecting `FAILED` after a cancel as asserting an unpromised ordering. Record
  it in this file before changing that test. Outcome: no test expected `FAILED`. Four
  tests expected the observing operator's pipeline or operator ID, which led to the
  refinement in D1, and the query profiler relied on the old gap (D1).
- [D7 holds the load lock slightly longer, across the pin] → The pin is a CAS on a
  counter plus registration in the context. Readers of a published index stay on the
  lock-free fast path. Run the index allocation and stress tests before and after.
- [D5 touches a shared memory path used by every query] → Keep the allocation-budget
  tests and `DatabaseMemoryTest` green, and add the two scenario tests from the
  memory-manager delta.
- [Repeated-run proof is local to the 12-core dev container] → 50/50 is required on
  that machine. Report the exact command, count, and parallelism. The full `check` gate
  is still run twice at the end to show it is green without reruns.
- [D3's cause is unconfirmed] → D1 covers every failure recorded after the cancel, which
  includes all identified candidates. A recurrence would point to a failure recorded
  before the cancel. The maintainer accepted 0 reproductions in 150 runs as sufficient
  for the current project state.
- [A candidate root cause is wrong] → Every fix task starts with reproduction on the
  unchanged tree. A contradiction stops the task and updates this design, as described
  in Context.
