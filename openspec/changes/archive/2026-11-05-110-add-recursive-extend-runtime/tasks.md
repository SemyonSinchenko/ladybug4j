# Tasks

Read `design.md` D1–D8 first. Package roots: `graph/src/main/java/io/github/semyonsinchenko/ladybug4j/graph/` and `processor/src/main/java/io/github/semyonsinchenko/ladybug4j/processor/`. The specs are `specs/graph/recursive-runtime/spec.md` and `specs/processor/pipeline-runtime/spec.md` in this change.

## 1. Module wiring and public surface

- [x] 1.1 Wire the module edges:
  - In `graph/build.gradle.kts`, add `implementation(project(":catalog"))` and `implementation(project(":storage"))`, and the test dependencies `testImplementation(testFixtures(project(":common")))` and `testImplementation(testFixtures(project(":storage")))`. Add `java-test-fixtures` only if task 2.x needs a shared fixture.
  - In `processor/build.gradle.kts`, add `implementation(project(":graph"))`.
  - Do not change `dependency-edges.json`; every edge is already allowed.
  - Verify with `timeout 600s ./gradlew checkDependencyEdges :main:test --tests '*DependencyScannerTest*' --no-daemon`.
- [x] 1.2 Create the D6 public types in `graph`, with Javadoc that states ownership and lifetime:
  - records: `RecursiveGraph` (with nested `NodeExtent`, `RelStep`) and `RecursiveRun` (with `StateSlot`);
  - enums: `Activation`, `SlotSource`, `SlotCombine`;
  - interfaces: `LevelExecutor`, `LevelJob`, `IterationControl`, `EdgeStep`, `LevelSink`;
  - classes: `FrontierView`, `FrontierRuntime` (stubbed until group 2).

  Validate the records eagerly: at most 4 state slots, `maxLevel` in `0..Integer.MAX_VALUE - 1`, a non-negative threshold, step table indexes in range, and column 0 present in every step projection.

  Add one `SupportEntry` per public type to `GraphContracts` (`implemented`, scope "runtime only; no Cypher surface until change 111", the ownership of D6) and add `LBJ-graph-multiplicity-overflow` to the registry. Add one row per entry to `docs/not-for-humans/architecture-map.md`, with its native counterpart from D6. Add the ownership expectations to `OwnershipMetadataTest`.

  Verify: `GraphContractsTest`, `ArchitectureMapTest` and `OwnershipMetadataTest` pass. Record-validation unit tests reject each invalid input with a message naming the field.

## 2. Frontier runtime in `graph`

- [x] 2.1 Implement the D3 buffer layout in `FrontierRuntime`:
  - `stamp` / `visited` / `multiplicity[2]` / `state[2][k]` / `bitmap[2]` per node table, plus the two sparse SoA lists. Use `ScratchBuffers.allocate(bytes, governor, scope)`, with checked `Math.multiplyExact` sizing before allocation.
  - Allocate optional buffers only when their feature is used (multiplicity, `k > 0`, first-visit).
  - `close()` is idempotent and releases every lease.

  Unit tests:
  - reserved bytes match the formula for each feature combination;
  - zero state bytes when `k == 0`;
  - a governor limit below the size fails with the managed memory error, and outstanding bytes return to baseline;
  - double close is a no-op.
- [x] 2.2 Implement the run loop with the expand and apply phases (D4):
  - per-slot state: an open `RelTableScan` per step and direction, a bound-ID `ValueVector`, a neighbour `DataChunk` of `Limits.DEFAULT_VECTOR_CAPACITY` with state columns, an outbox bucketed by `(target table, partition)`, and primitive counters;
  - morsel cursor and morsel size per the spec formula, rounded up to a multiple of 64; partitions of a power-of-two span of at least 4096 nodes, about `4 × slots` per table;
  - sparse levels run inline (`LevelExecutor` is not called); dense levels call `executor.run(jobs, expand)` and then `executor.run(jobs, apply)`;
  - level end: one-way sparse→dense switch on `> threshold`, sorted sparse list, `LevelSink.level` called on the coordinator, stop on an empty level, `maxLevel`, a `false` from the sink, or `stopRequested()`;
  - walk and first-visit activation, `Math.addExact` multiplicity with the `LBJ-graph-multiplicity-overflow` diagnostic, min/max slot combine, `CARRY` / `EDGE_COLUMN` slot sources with null skipping;
  - epoch-based reuse across runs;
  - run counters (source runs, levels, entries per level, edges scanned, edge-step calls, rows in and out, dense switches, inline and dispatched levels), kept as slot-local `long` fields, merged on the coordinator after each round, and exposed as primitive accessors on `FrontierRuntime`. Do not add a new public type for them; `processor` copies them into `QueryProfile` (task 3.3).

  Use primitive counted loops, with no streams, boxing or lambdas per entry or edge. Add tests in `graph/src/test` over `InMemoryTables` with an inline single-thread `LevelExecutor` and a small `ExecutorService`-backed multi-slot `LevelExecutor`:
  - BFS levels vs a plain-Java reference BFS, on seeded graphs with cycles, self-loops, parallel edges and an unreachable component;
  - walk multiplicities vs adjacency-matrix powers;
  - multiplicity overflow;
  - max level, empty level, both directions;
  - two relationship tables across three node tables (`City`/`State`/`Country`);
  - every slot source/combine pair, including null edge values.
  - first-visit same-level combination (design D4 order: stamp check before `visited`). Two edges reaching node 5 at level 1 with `ts` 7 and 3, under MIN, give 3; under MAX they give 7. Two shortest walks to one node give first-visit multiplicity 2. A node reached again at a later level is still pruned.
- [x] 2.3 Add frontier switching and determinism tests:
  - the same run with threshold 1000, 0 and above the node count gives identical levels, multiplicities and states, with dense-switch counts 1, dense-from-start, and 0;
  - exact-once morsel coverage over two node tables with a partial final morsel, at 1, 2 and 8 slots;
  - ten repetitions per slot count give byte-identical output;
  - 1000 consecutive runs on one instance each equal a fresh instance, and no native allocation happens after the first run's largest level (assert governor reservation count and bytes stay flat).
- [x] 2.3a Rework capacity and sparse cost (review round 1, findings F4 and F7; spec `Repeated runs reuse their buffers` and `Sparse levels cost what they contain`, design D4 "A sparse level" and "Outbox capacity"):
  - Remove the cross-slot pre-sizing loop in `FrontierRuntime.run` (lines 226-233 in round 1). Bucket capacity grows only from the slot's own contributions.
  - Give sparse levels their own apply path:
    - write activated entries straight into the next sparse list;
    - apply only the touched partitions;
    - set no bitmap bits;
    - build the bitmap from the list only on the switch to dense;
    - skip the per-run bitmap clear when the previous run never went dense.
  - `chooseRepresentation` no longer rebuilds the sparse list by scanning bitmap words. Sort the at most `threshold` entries by (table index, offset) as before.
  - Add a package-private bitmap-word counter as a test seam.
  - Tests:
    - inline runs repeated 1000 times make no native allocation after the first;
    - a 4-slot dense run repeated 100 times keeps each slot's per-partition capacity at most twice that slot's own peak (floor 64);
    - sparse runs on 1 000- and 1 000 000-node tables with the same reachable subgraph give zero bitmap words touched and identical levels;
    - the 1000-run reuse test is relaxed to inline runs, per the revised spec.
- [x] 2.4 Implement and test the `EdgeStep` call and the state-column gather (D5):
  - the gather happens only when `k > 0`, once per neighbour batch, through `prefixOffsets()`;
  - the step is called once per neighbour batch, only when present; a `false` return or an empty selection skips the batch.

  Tests:
  - a test `EdgeStep` that keeps `ts >= stateColumn(0)` reproduces a plain-Java time-respecting reachability reference;
  - a throwing step fails the run, reports no later level, and leaves no outstanding governor bytes;
  - with no step and `k == 0`, `EDGE_STEP_CALLS == 0`, there are no reserved state bytes, and neighbour chunks hold only the ID and projected columns.
- [x] 2.5 Add stop-request tests:
  - `IterationControl` is checked before each level and each source run, per morsel and per neighbour batch. A control that trips mid-dense-level ends every slot within one neighbour batch, and the partial level is never passed to `LevelSink`.
  - `LevelSink` returning false ends the run after that level.

  Verify with call-count assertions on a counting control.
- [x] 2.6 Add `graph` allocation-budget tests with `AllocationBudget` (common test fixtures), on the coordinator thread for inline sparse levels and on executor threads for dense levels (sum `ThreadMXBean` per-thread bytes):
  - revised spec `No per-node or per-edge objects` (review finding F3): a warmed runtime on a hub with 10 000 and with 100 000 edges allocates at most `jobs × 1024 + neighbourBatches × DataChunkPool.borrowShellBudgetBytes(neighbour vector count)`. Count the neighbour batches with the runtime's own counter or a test counter;
  - the same number of batches with 1 edge per batch and with full 2048-edge batches: bytes per batch for full batches are at most those for 1-edge batches plus 64, which shows nothing grows per edge (review round 4, F15);
    - the comparison is one-sided, because a less-warmed 1-edge path can allocate more and that is not per-edge growth;
    - warm each case until it reaches steady state, at least 20 000 runs before measuring, so that the measurement does not depend on JIT tier;
    - the test must pass in 10 consecutive isolated runs (`--tests '*batchAllocationDoesNotGrowWithEdgesPerBatch*' --rerun-tasks`) as well as in the full suite;
  - the runtime's own code allocates nothing per batch. Do not change storage or the in-memory fixture's per-batch `VectorView` shells; they are within the storage contract;
  - document the per-job constant and the borrowed-scan allowance in the `FrontierRuntime` Javadoc.

  Verify: `timeout 600s ./gradlew :graph:test --no-daemon`.

## 3. Iterative pipelines in `processor`

- [x] 3.1 Add `TaskScheduler.isWorkerThread(Thread)`, using the existing `workers` list.
  - Add the package-private `IterativeSink extends PhysicalOperator`, with `void iterate(LevelRunner runner)`, `isSource() == isSink() == true` and no children.
  - Add the plan check: `Pipeline` or `PhysicalPlan` construction rejects an `IterativeSink` in the root pipeline or alongside other operators, with an `IllegalStateException` naming the operator id, before shared states exist.

  Tests in `PipelineRuntimeTest` (or a new `IterativePipelineTest`) for both rejections, and for `isWorkerThread` true on a worker and false on the test thread.
- [x] 3.2 Implement `LevelRunner implements LevelExecutor`:
  - it fails with `IllegalStateException` if constructed on a scheduler thread;
  - it creates `slots = pipeline.workerCount(options)` slot contexts once: a WORKER `MemoryScope` child, profile counters and an `IterationControl` that calls `checkCancelled(operatorId)` and `completedAt(pipelineIndex)`;
  - `run(jobs, job)` submits through `TaskScheduler.submit` and awaits with the same logic as `Task.await`. Extract that await into a shared package-private helper rather than duplicating it: query deadline, a single join window after cancellation, `cancel(false)` abandon, `ExecutionTimeoutException` naming the pipeline, and a `RejectedExecutionException` mapped to `LBJ-processor-execution-cancelled`;
  - it merges slot counters into `QueryProfile` after each join.

  Change `Task.run` so that an iterative pipeline creates its shared states, calls `sink.iterate(runner)` on the calling thread instead of submitting workers, then follows the existing failure, `recordPipeline` and finalize path. Implement the D1 slot ownership states (`IDLE`, `RUNNING`, `DONE`, `ABANDONED`, a per-slot `AtomicInteger`):
  - `LevelRunner.close()` closes only joined (`IDLE` or `DONE`) slots;
  - an abandoned slot is closed by its own job on exit. If the job is still running when production ends, the existing query-scope closure closes the slot and reports its leases, as for abandoned `Task` workers (D1). Do not add deferred query-scope or shared-state closure;
  - `FrontierRuntime` buffers close with the operator shared state on the existing production-end path, never from `LevelRunner`.

  Verify in 3.4's stuck-job test:
  - after the timeout and before the job is released, the slot scope is still open and the coordinator has returned;
  - after release, the job closes its slot on its own thread, and its next buffer access, if any, fails deterministically rather than reading released memory;
  - a job cancelled while queued leaves an `ABANDONED` slot that the query-scope closure closes;
  - the CAS race (job finishing exactly at the timeout) is covered by a test seam that orders `DONE` before `ABANDONED`: the coordinator then closes the slot itself.

  Verify: existing `PipelineRuntimeTest` timeout and cancellation tests still pass unchanged.
- [x] 3.3 Add the D7 `QueryProfile.Metric` values and the per-level JFR event. Add `PredicateEdgeStep implements EdgeStep`, which wraps `ExpressionEvaluators.create(...)` and `select(...)` over the slot's neighbour chunk (as `Filter`), with a closing lifecycle tied to the slot scope.

  Add a test iterative operator to `TestPlans` (`RecursiveTestOperator`): it runs `FrontierRuntime` over in-memory tables for a list of sources, writes `(source, target, level, multiplicity)` rows into a shared state, has an optional result limit that calls `completeAt`, and has an optional `PredicateEdgeStep`. Add a dependent test source that scans that shared state.

  Tests:
  - an end-to-end plan returns rows equal to a reference;
  - `weight > 5` through `PredicateEdgeStep` in `INTERPRETED` mode keeps only weights 6 and 9 of {3, 6, null, 9};
  - the profile reports source runs, levels, entries per level, edges scanned, step rows in/out, one inline and one dispatched level.
- [x] 3.4 Add the cancellation, early-completion and timeout tests on the test operator:
  - cancel mid-dense-level: `LBJ-processor-execution-cancelled`, no later level, no leaked lease in the query scope report;
  - cancel after the first source: no second source run;
  - limit 5 reached in level 3: no further level or source, the dependent pipeline sees the recorded rows, one `EARLY_COMPLETIONS`, no error;
  - a level job ignoring cancellation beyond a shortened join timeout: an `ExecutionTimeoutException` naming the pipeline, the job abandoned without interrupt (reuse the `anAbandonedWorkerIsNeverInterrupted` pattern), no further level;
  - the scheduler closing during a level gives the cancellation diagnostic.
- [x] 3.5 Add the deadlock test:
  - a `TaskScheduler.create(2)` runs 16 concurrent executions from 16 caller threads, each with a `RecursiveTestOperator` forced dense (threshold 0) and 4 slots, plus 8 concurrent ordinary multi-worker pipelines (`NumberSource`);
  - every execution finishes within 60 s (join the caller threads with a timeout and fail with a thread dump otherwise) with results equal to a single-query run, and `queuedJobs() == 0` afterwards.

  Also test that `LevelRunner` constructed inside a scheduler job fails before submitting.

  Verify: `timeout 600s ./gradlew :processor:test --no-daemon`.
- [x] 3.6 Add the processor allocation test: repeated warmed executions of the test operator on two graph sizes, measured on the coordinator thread (`AllocationBudget`) and on workers (`scheduler.workerAllocatedBytes()` deltas). The bound has three parts (review round 2, F13):
  - **Engine setup:** the existing per-execution allowance of 16 KiB per plan operator (`Connection.java:59`), plus that same 16 KiB once per level slot (review round 3, F14). A slot is a worker of the iterative operator, with its own scope, bound and neighbour chunks, buckets and control, just as each `Task` worker builds its own state. AGENTS.md allows setup that scales with plan size and worker count, and the existing 16 KiB constant was calibrated for one worker. So the bound is `16 KiB × (plan operators + slots)`. Do not add any other allowance.
  - **Borrowed scan setup:** `slots × scans per slot × S`, where `S` is the measured cost of opening and closing one scan of the same `RelTableSource` fixture in isolation. Measure `S` in the same test, on the same thread, after warmup, with `ThreadMXBean`; it is not a constant. Opening relationship scans per slot is per-execution, plan-sized setup that the storage contract owns, so the processor allowance does not cover it, just as the per-batch shells in task 2.6 are not covered.
  - **Steady state:** `jobs × 1024 + neighbour batches × borrowShellBudgetBytes`, as in task 2.6.

  Assert:
  - total measured bytes are at most the sum of the three parts, for 1 and 2 slots;
  - the total minus the measured scan setup does not grow with edges beyond the per-batch shells: 10 000 and 100 000 edges differ by at most `Δbatches × borrowShellBudgetBytes + 64`.

  Do not change storage or `InMemoryRelTableScan`. Do not raise the 16 KiB constant.

## 4. Support metadata and gates

- [x] 4.1 Run `make support-matrix` and `make build-manifest`. Confirm that `support-matrix.json` gains only the new `graph` entries and the overflow diagnostic, and that `RecursivePath` and `LBJ-parser-unsupported-patterns` keep their status (variable-length Cypher still fails in the parser). Check `ProposalPlaceholderAuditTest` still passes.
- [x] 4.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Report every file changed and the tests run. No JMH run is required (design D5).

## Workflow follow-up

- The operator commits from the host; check `git status --porcelain` for untracked files of this change before archive.
- Archive the change after review, syncing `graph/recursive-runtime` (new) and the `processor/pipeline-runtime` additions into `openspec/specs/`.
