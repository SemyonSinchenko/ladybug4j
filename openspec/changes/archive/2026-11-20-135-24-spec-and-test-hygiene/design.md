# Design

## D1. C1: the first error survives a join timeout

Conflict:
- `processor/pipeline-runtime` "First-error propagation and cancellation", scenario "Join timeout":
  a cancelled execution whose workers miss the join timeout failed with the timeout diagnostic, and
  any earlier first error was kept as suppressed.
- "Cancellation outranks later failures": cancellation is the first error from the moment it is
  requested, and no later failure replaces it.

Resolution: the join timeout is never the execution's error. A join waits for one join timeout only
after the cancellation flag rose, and the flag rises only after a first error was recorded:
- `ExecutionContext.cancel()` records the cancellation first;
- `recordFailure` records the failure first.

So a first error always exists when a join times out. `Task.run` now throws that first error and
attaches the `ExecutionTimeoutException` of the join to it as a suppressed exception.
`ResultStream.awaitFirst` does the same for an interrupted consumer. The rule covers both a
cancellation and a worker failure that came before the timeout, because both are recorded before
the flag rises.

Unchanged:
- A query deadline is still recorded as the first error when it passes first, so the queries that
  time out keep `LBJ-processor-execution-timeout`.
- `ResultStream.close()`, a consumer-initiated close that cannot finish within the join timeout,
  still fails the close call with the timeout diagnostic, because that is the outcome of the close
  operation, not the execution's error. The requirement "Closing a stream early" now says so.

Tests:
- `PipelineRuntimeTest.aCancelledExecutionWhoseWorkersMissTheJoinTimeoutFailsWithTheCancellation`
  (new);
- `theJoinAfterCancellationIsBoundedByOneJoinTimeoutAndKeepsTheFirstError`;
- `IterativePipelineTest.stuckFrontierJobThroughTaskStartsNoFurtherLevel`.

## D2. C4: the operator oracles are a named compatibility area

`project/baseline` "Permanent compatibility suite areas" gains a query execution oracle area. It holds
the seven native-oracle requirements of `processor/pipeline-runtime`: aggregate, distinct, order-by,
recursive extend, path value, optional queries, and subquery queries. A new capture there must cover
a shape whose native result is the open question, which matches the AGENTS.md rule for semantic
cases.

## D3. Scenarios a fresh clone cannot check

Two scenarios inspect the sites that change 25 listed in `data/contract-facts.tsv`, a file that
exists only in scratch:
- `architecture/ladybug-contracts` "No second type vocabulary";
- `common/contract-surface` "No second definition".

They are removed, and the contract table tests still cover both rules. OpenSpec rejects a MODIFIED
block that drops a scenario, so each requirement is removed and re-added under a new name with its
other scenarios:
- "Type support read from the contract table" becomes "Type support decisions read the contract
  table";
- "Single definition of format and limit facts" becomes "One definition of each format and limit
  fact".

## D4. Change narration and measurement logs

Every main-spec line that said "before/after this change", "as before this change", or "this change
supports" is either rewritten as an absolute statement or loses the clause. A clause is dropped where
a golden or unit test already pins the diagnostic text.

Scenario names that say "unchanged" keep their names, because renaming them would need a remove-add
pair. Only their WHEN/THEN text changed.

Measurement logs:
- `processor/pipeline-runtime` "Secondary index scan operator", scenario "LDBC native equality"
  (SF0.1, which `check` cannot run), is removed. The perf-harness SF0.1 compatibility check covers
  it. The requirement is re-added as "Secondary index scan rows".
- `processor/pipeline-runtime` "Bounded per-bound-node cost of extend", the "within 8 times native"
  log: change 135.15 already removed it.
- The `optimizer/graph-aware` lines the proposal cites (~:393-398) are not measurement logs. They are
  "Estimates on the final plan", "Optimization preserves results", and "Measured work savings", and
  all three are checked by golden tests in `check`. They stay unchanged.
- `benchmark/perf-harness`: see D8.

## D5. Allocation-test policy

Facts from the audit:
- About 40 requirements demand absolute per-thread byte budgets.
- The shared helper warmed up for 20,000 calls, then measured rounds until one met the budget, at
  most 50 rounds or 10 s, in parallel test JVMs.
- Allocation-budget classes took about 45-50 % of the summed test time.

Load made the JIT finish late, so a round that still contained compile-time allocation or a stray
object failed a zero budget.

Rules (`project/baseline` "Steady-state allocation measurement", `common/vector-memory`
"Steady-state allocation budgets"):
1. **Growth per extra unit.** A round runs the body `n` times, then `2n` times, and takes the growth
   of allocated bytes between the two runs. Allocation that does not scale with the units cancels
   out.
2. **Tolerance in objects.** The growth is reduced by four objects of 64 bytes before it is divided
   by `n`. This covers one-off allocation: JIT deoptimization, class loading, a lambda capture.
   Steady allocation of even one small object every eighth call is still about two bytes per call,
   far above the tolerance over 2,000 calls, and still fails.
3. **Fixed round count.** At most 20 rounds, stopping at the first that meets the budget. The wall
   time cap is removed, so the outcome does not depend on machine speed.
4. **Serial task.** Allocation tests carry the JUnit tag `allocation`, which every module's `test`
   task excludes. Each module's `allocationTest` task:
   - runs them with the `test` task's classpath, JVM arguments, system properties, environment and
     inputs;
   - runs after its own module's `test` task (`mustRunAfter`; see D8.1 for why not after every module's);
   - runs one JVM at a time across the build, through a shared build service with one usage slot.

   `check` depends on it, and `make allocation-test` runs it.

The helper keeps its API (`assertAtMost`, `bytesPerIteration`, `assertSteadyState`,
`assertRowCountIndependent`), so the 122 call sites in 45 files migrate through the helper. Tests
that difference two sizes themselves (row-count independence) keep doing so.
`.agents-memory/135-24/tag_allocation_tests.py` tagged 102 test methods. It tags every test method
whose body, or a same-class helper it calls, measures allocation through the helper or
`ThreadMXBean`. One method was excluded by hand:
`ResultStreamTest.aHighDegreeExpansionParksMidTupleAndResumesExactlyOnceInOrder`. It reads allocated
bytes only to tell which worker threads ran, and asserts no budget.

Tests that read `ThreadMXBean` themselves instead of calling the helper keep their own loops:
- Some already difference two sizes: `ResultDrainTest` with slopes over 50 and 450 batches, and the
  Arrow export tests.
- Others assert a loose one-shot bound, not a steady-state budget:
  - `SemiMaskMemoryTest`: under 1 KiB for one mask build;
  - `PageFileCheckpointTest`: under one page per pooled check;
  - `SharedSegmentsTest`.
- The spike's own experiment test.

They carry the `allocation` tag and run serially like the others.

The requirements that named `ThreadMXBean` now refer to the steady-state allocation measurement,
which still uses it:
- `pipeline-runtime`:
  - "Recursive extend allocation";
  - "Path-property probe memory and cleanup";
  - "Steady-state allocation across a WITH boundary";
- `vector-memory` "Nested lifetime and pool reuse";
- `query-specific-simd` "Steady-state allocation budget";
- `scalar-engine`:
  - "Steady-state allocation budget";
  - "List execution allocation and lifetime";
  - "Struct, map and union execution allocation and lifetime";
- `recursive-runtime` "No per-node or per-edge objects";
- `arrow-export`:
  - "Batch production allocates bounded memory";
  - "Nested export allocation bound";
- `id-hash-join` "Steady-state mark and count probe allocation";
- `order-by` "Nested sort cleanup and allocation";
- `native-node-scan`:
  - "List scan memory and cancellation bounds";
  - "Struct, map and union scan memory bounds";
- `indexes` "Rebuilt index data is off-heap";
- `baseline` "In-memory scans meet the steady-state allocation budget";
- `memory-manager` "No manager call on steady-state batches".

The `perf-harness` ones are in D8.

## D6. Wall clock, GC, races and timeouts

- **Wall clock.** `common/memory-manager` "Bounded waits with managed denial" measures its timeout on
  the manager's clock, which a test may inject. "Wait times out" no longer asserts "no earlier than
  200 ms and within 5 s". A new scenario, "Wait does not end early", covers the lower bound on the
  injected clock. `project/baseline` "Timeout tests on an injected clock" states the general rule.
- **GC.** `codegen/query-specific-simd` "Bounded reclaimable cache", scenario "Eviction", now asserts
  structurally that the cache holds no reference to an evicted stage. The weak-reference clearing
  check carries the tag `gc` and runs in `gcTest`, which no gate reaches (`project/baseline`
  "Garbage-collection checks outside the gates"; `make gc-test`).
- **Races.** "Stable concurrency and allocation tests" is re-added as "Forced interleavings in
  concurrency and allocation tests". Its scenario "Fixed flaky test" named the tests one change had
  stabilized. The new scenarios are:
  - "Outcome set": a race may end in any outcome the specification allows;
  - "Repeated under load": 50 repetitions while a full `check` runs.

  The rewritten tests are listed in D7.
- **Timeouts.** Every Gradle `Test` task has a timeout: by convention 20 minutes in
  `LadybugJvmPlugin`, unless the module sets its own (`project/baseline` "Bounded test task
  timeouts").

## D7. Rewritten flaky tests and enforcement gaps

Each known load-flaky test now forces the interleaving it asserts on:

1. **Cancellation.** `QueryCancellationHarnessTest` was already forced by change 87, so it is
   unchanged. `InterruptSafeDatabaseTest` let its workers leave their page loads as soon as close
   started. They now stay until the connection's execution is cancelled
   (`Connection.runningExecution()` seam).
2. **Client export, cancel between batches.** Releasing a stream does not wait for the cancelled
   workers, so asserting zero client bytes right after the release assumed an unpromised order. The
   test now waits for production to end first (`ClientSession.awaitProductionEnded` seam).
3. **Result stream, failure after the first batch.** The injected failure waits on a latch that
   opens after the consumer's first `next()`.
4. **Prepare races close.** Two seams force each session-closed branch, for borrowed and owned
   databases: `ClientSession.PrepareStep`, at planning and once the handle is registered. A
   sequential test covers the "handle that close then closed" branch. The random race tests now
   assert only the outcome set (`project/baseline` "Forced interleavings...", scenario "Outcome
   set").
5. **Page cache.** The cause was arithmetic. The scan database's batches are about 1 MB, up to four
   are in flight, and three connections run at once, so worst-case demand is about 17 MB against a
   4.5 MiB budget. Whether a query was denied depended on how fast its consumer drained. The budget
   is now computed from the largest measured batch, with 4.5 MiB as a floor. Each connection evicts
   the cache between rounds, so the eviction path is still exercised.
6. **Scheduler close.** The stalling worker holds its thread until the close has drained the queue,
   so the second job is always the cancelled one.
7. **Generated-region cancel.** The harness hands out the batches after the cancel point only once
   the flag is raised, so the bound `evaluated <= 5 + threads` always holds.
8. **Codegen compile threads.** This was a production bug.
   - Cause: production's outcome is sealed before the consumer sees the end of the stream, but
     production is done only later. A consumer that closed a stream it had read to the end in that
     window called `context.cancel()` on a finished execution. Code generation then dropped the
     compile request the execution had queued.
   - Fix: `ResultStream.cancel()` now does nothing once production ended (`StreamingTask.ended()`),
     as `main/client-session` "Cancellation from any thread" already requires ("Cancelling a handle
     whose stream ended ... SHALL do nothing").
   - Test: `ResultStreamTest.closingAStreamReadToItsEndBeforeProductionIsDoneCancelsNothing` forces
     the window through the `StreamingTask.beforeProductionDone` seam.

`DatabaseMemoryTest.concurrentQueriesNeverExceedTheBudget` no longer depends on chance, because its
budget leaves room by construction. It is unchanged.

Every rewritten test passed 50 of 50 repetitions with `make repeat-test COUNT=50 PARALLEL=24`.

The test seams are package-private and do nothing unless a test installs them.

Enforcement gaps (task 2.4):
- **Stage cache key inputs:** `StageCacheTest` checks that input nullability, input physical type,
  and the `verify` and `fault` settings change the key, that mode and the adaptive threshold do not,
  and that two stages differing only in a literal share one key.
  - Finding: the key has no separate "semantic settings" field. Its only settings are `verify`
    (debug mode) and `fault`.
  - What covers the rest: the archived change 21 design meant the string and date semantics
    versions by that phrase, and kernel versions and the definition body fingerprint now cover
    them. The requirement text "Canonical cache key" is left for the maintainer to reword.
  - Not in the key: `maxSourceChars`. This is harmless, because each database has one cache with
    fixed options.
- **Forbidden dependency edges:** `DependencyScannerTest` checks the invariants of "Module dependency
  invariants" against the committed `dependency-edges.json`, the three forbidden edges transitively.
  It also injects compiled references `processor -> codegen`, `tools -> main` and `planner ->
  storage` and asserts each one is reported.
- **String batch after eviction:** `StringBatchAfterEvictionTest` holds string batches, evicts every
  page, refills the cache, and compares every value. The exported-client-batch half of that scenario
  is covered by the existing Arrow export lifetime tests, not by this test.
- **Client-results governor not in region mode:** `ClientResultsGovernorModeTest` runs with default
  options. The execution governor runs in region mode, while the result governor and the
  session-table export governor are in `OWNER` mode.

Wall clock: `MemoryManager` gained a package-private constructor that takes a clock, which is read
only inside a wait. `MemoryManagerTest.waitTimesOutOnItsClockAndLeavesTheTotalUnchanged` advances
that clock, and `DatabaseMemoryTest.aDeniedAdmissionRunsNoOperatorAndCountsADenial` loses its
200 ms lower bound. GC: `StageCacheTest` walks everything reachable from the cache before and after
eviction. The two weak-reference tests carry the tag `gc`.

## D8. Performance harness

`benchmark/perf-harness` had 83 requirements, and 30 archived changes had modified it. Each
requirement was classified:

1. **Verified by `check` or by the harness self-tests (wholly or partly).** These stay.
2. **Holding session-tunable constants.** These constants now live in one committed file,
   `benchmark/harness/harness-config.json`, with flat dotted keys and the schema
   `ladybug4j.harness-config/1`:
   - runner defaults;
   - the warm-up quiet span (3 s) and quiet compilation time (30 ms);
   - the complete series length (10,000);
   - the slow-execution factor (1.5);
   - the storm count (10) and the number of listed entries;
   - the load window (10 s) and the load join timeout;
   - the `smoke`, `full` and `grid` JMH presets;
   - the noise rule (3 % drift, 5 % spread);
   - the disabled idle states (C1E, C6);
   - the fork-spread flag (1.3);
   - the checkpoint steady-state windows (20 s, 30 runs, 5 s).

   The readers:
   - **Java runner:** `HarnessConfig`, used by `RunnerOptions`, `BenchmarkWorker`, `ExecutionSeries`,
     `JitFacts` and `LoadWorker`. The runner help text takes its defaults from the file.
   - **build-logic:** `JmhPreset`, through a copy on the plugin classpath.
   - **Python kit:** `harness_config.py`, read by `native_runner.py`, `session.py`,
     `checkpoint2.py`, `checkpoint3.py` and `rebaseline.py`.

   The self-tests run in `check`:
   - `HarnessConfigTest`;
   - `JmhPresetConfigTest`;
   - the offline check, which runs `harness_config.self_test_problems` and `hard_coded_problems`.

   Together they assert every key's kind, that the classpath copies equal the file, and that no
   reader keeps a literal copy. The values did not change.

   The 15 requirements that held such a constant now name the configured quantity. A scenario that
   needs a concrete number states the configured value it assumes. The new requirement "Committed
   harness configuration" states the rule.
3. **Neither verified nor tunable.** These 13 requirements are removed; the kit keeps the behavior,
   and the archived designs keep its record:
   - Dataset build output is checkpointed and local;
   - Scripted remote measurement session;
   - Instance facts and CPU placement;
   - Session noise calibration;
   - Baseline trees in a session;
   - LDBC execution benchmark parameters;
   - Typed data without native divergences;
   - Cut steps leave no process behind;
   - Per-fork medians in the result;
   - Diagnostic index of a checkpoint session;
   - Instructions per bound node and per edge;
   - Instructions per input row of grouping;
   - Cut cells keep finished queries.

   Two of them, "Typed data without native divergences" and "Per-fork medians in the result", could
   be tested. A later change that adds those tests may restore them.

Left in the scripts on purpose: the per-gate window lists and thresholds in `checkpoint*.py`,
`scale_map.py` and `instructions.py`, such as `GATE_MAX_FORK_SPREAD`. They belong to the gates of
specific archived changes, not to standing requirements.

## D8.1 Evidence (task 3.1)

### `check` time

Measured on AWS c7i.4xlarge instance A (16 vCPU), with a clean tree and no build cache:
`./gradlew check --no-daemon --continue --no-build-cache --profile`, run back to back on the same
host.

| Tree | Wall time | `main:test` | Sum of `allocationTest` | Failures |
|---|---|---|---|---|
| HEAD (`git archive HEAD`) | 16 m 37 s | 826 s | — | `checkDatasetManifest` (pre-existing LSQB pin); `pythonTest` (the host's Python environment); `HashJoinPartitionTest`, `KernelJitStabilityTest` (load) |
| change, allocation tests after every module's `test` | 28 m 5 s | 850 s | 654 s | `checkDatasetManifest`; `pythonTest` (host environment) |
| change, allocation tests after their own module's `test` (kept) | 17 m 26 s | 827 s | 647 s | `checkDatasetManifest`; `pythonTest` (host environment) |

In the first form, the serial allocation tasks waited for `main:test`, the longest task at about
14 minutes, and then ran one after another. That added the whole serial run to the wall time. The
kept form orders each `allocationTest` after its own module's `test` task. A build service with one
usage slot still runs them one at a time across the build, so they overlap with the `main:test` JVM.
The net cost is about 49 s (5 %).

Removing the allocation tests from the parallel module tests shortened those tasks:
- `storage:test`: 292 s → 59 s;
- `processor:test`: 205 s → 62 s.

Every allocation test passed in both runs with the change.

The laptop timings of this session (19 min) are not evidence: the maintainer's laptop runs many
background processes.

### Repetitions under load

Measured on AWS c7i.4xlarge instance B. Each rewritten test ran 50 times with `make repeat-test
COUNT=50 PARALLEL=4`, while a second copy of the tree ran `./gradlew check --no-build-cache
--rerun-tasks` in a loop. All of them passed 50 of 50:
- `GeneratedRegionSemanticsTest.aCancelledExecutionEvaluatesNoFurtherBatchAndLeaksNothing`;
- `QueryCancellationHarnessTest`, the whole class: its race tests are parameterized, so the runner
  cannot select one of them by name;
- `ClientExportTest.aCancelBetweenBatchesFailsTheNextRequestAndKeepsTheReadBatch`;
- `ClientSessionTest`:
  - `aCloseAfterTheHandleIsRegisteredFailsThePrepareAsSessionClosed`;
  - `aCloseDuringPlanningFailsThePrepareAsSessionClosed`;
  - `aPrepareRacingTheCloseOfAnOwnedDatabaseLeavesNoHandleBehind`;
  - `aPrepareThatEndsBeforeTheCloseReturnsAHandleTheCloseCloses`;
- `CodegenModesTest`:
  - `aCompileFinishingAfterTheQueryServesTheNextExecution`;
  - `closingTheDatabaseStopsTheCompileThreads`;
- `DatabaseMemoryTest.concurrentQueriesNeverExceedTheBudget`;
- `DatabasePageCacheTest.concurrentQueriesReturnTheirSequentialResultsUnderASmallPageCache`;
- `InterruptSafeDatabaseTest.closingWithACancelledQueryStillReadingInterruptsNoWorker`;
- `PipelineRuntimeTest`:
  - `closingTheSchedulerCancelsQueuedWorkerJobs`;
  - `aCancelledExecutionWhoseWorkersMissTheJoinTimeoutFailsWithTheCancellation`;
- `ResultStreamTest`:
  - `aFailureAfterTheFirstBatchDiscardsTheUntakenBatches`;
  - `closingAStreamReadToItsEndBeforeProductionIsDoneCancelsNothing`;
- `MemoryManagerTest.waitTimesOutOnItsClockAndLeavesTheTotalUnchanged`.

`HashJoinPartitionTest` and `KernelJitStabilityTest`, which failed in the HEAD run above, are not
rewritten by this change. They are candidates for a follow-up.

## D9. Proposed AGENTS.md "Evidence" wording (for the maintainer)

Replace the first bullet of "Hot paths: object graph, GC pressure, and allocation" → "Evidence" with:

> - A change to a hot path adds or updates an allocation-budget test. The test measures, with the
>   JDK `ThreadMXBean`, the growth of per-thread allocated heap bytes per extra batch, row or bound
>   node between two run sizes, after a fixed warm-up, through the shared `AllocationBudget` helper.
>   It asserts the budget above with the helper's tolerance of a few objects, never a raised budget,
>   and carries the JUnit tag `allocation`, so it runs in the serial `allocationTest` task.

This change does not edit AGENTS.md. The maintainer applies the wording.

## D10. Every rewritten requirement

| Capability | Requirement | Form | Reason |
|---|---|---|---|
| processor/pipeline-runtime | First-error propagation and cancellation | MODIFIED | C1 |
| processor/pipeline-runtime | Cancellation outranks later failures | MODIFIED | C1 |
| processor/pipeline-runtime | Bounded level waits | MODIFIED | C1 |
| processor/pipeline-runtime | Closing a stream early | MODIFIED | C1 (close call outcome) |
| processor/pipeline-runtime | Recursive extend results | MODIFIED | narration |
| processor/pipeline-runtime | Secondary index scan operator → Secondary index scan rows | REMOVED + ADDED | measurement log |
| processor/pipeline-runtime | Recursive extend allocation; Path-property probe memory and cleanup; Steady-state allocation across a WITH boundary | MODIFIED | allocation policy |
| project/baseline | Permanent compatibility suite areas | MODIFIED | C4 |
| project/baseline | Stable concurrency and allocation tests → Forced interleavings in concurrency and allocation tests | REMOVED + ADDED | races, narration |
| project/baseline | Steady-state allocation measurement | MODIFIED | allocation policy |
| project/baseline | In-memory scans meet the steady-state allocation budget | MODIFIED | allocation policy |
| project/baseline | Allocation tests run serially after the module tests | ADDED | allocation policy |
| project/baseline | Timeout tests on an injected clock | ADDED | wall clock |
| project/baseline | Bounded test task timeouts | ADDED | timeouts |
| project/baseline | Garbage-collection checks outside the gates | ADDED | GC |
| common/vector-memory | Steady-state allocation budgets; Nested lifetime and pool reuse | MODIFIED | allocation policy |
| common/memory-manager | Bounded waits with managed denial | MODIFIED | wall clock |
| common/memory-manager | No manager call on steady-state batches | MODIFIED | narration, allocation policy |
| codegen/query-specific-simd | Bounded reclaimable cache | MODIFIED | GC |
| codegen/query-specific-simd | Steady-state allocation budget | MODIFIED | allocation policy, narration ("stage-15") |
| expression/scalar-engine | Steady-state allocation budget; List execution allocation and lifetime; Struct, map and union execution allocation and lifetime | MODIFIED | allocation policy |
| graph/recursive-runtime | No per-node or per-edge objects | MODIFIED | allocation policy |
| main/arrow-export | Batch production allocates bounded memory; Nested export allocation bound | MODIFIED | allocation policy |
| processor/id-hash-join | Steady-state mark and count probe allocation | MODIFIED | allocation policy |
| processor/order-by | One order-key encoding per value form | MODIFIED | narration |
| processor/order-by | Nested sort cleanup and allocation | MODIFIED | allocation policy |
| storage/native-node-scan | List scan memory and cancellation bounds; Struct, map and union scan memory bounds | MODIFIED | allocation policy |
| storage/indexes | Index vocabulary read from the contract | MODIFIED | narration |
| storage/indexes | Rebuilt index data is off-heap | MODIFIED | narration, allocation policy |
| architecture/ladybug-contracts | Type support read from the contract table → Type support decisions read the contract table | REMOVED + ADDED | contract-facts.tsv scenario, narration |
| common/contract-surface | Single definition of format and limit facts → One definition of each format and limit fact | REMOVED + ADDED | contract-facts.tsv scenario |
| common/contract-surface | Contract package placement; Logical type table; Codec table; Index type table; Capability level vocabulary; Engine limits table; Open-domain defaults are explicit; Raw codes with a closed table are decoded first; Exhaustiveness gate; Type support classes and status | MODIFIED | narration |
| binder/query-binding | Unsupported binder categories; Unbound query shapes keep their stable codes; Value label field binding; WITH projection checks; Recursive patterns in optional matches are excluded; Exact-type corpus entries; Timestamp corpus entries | MODIFIED | narration |
| codegen/kernel-emitter | Value-semantic row operations are definitions; One definition per floating operation and type | MODIFIED | narration |
| function/byte-strings | SIMD enablement policy | MODIFIED | narration |
| parser/cypher | Projection modifiers | MODIFIED | narration |
| planner/logical-query | Path tracking plans | MODIFIED | narration |
