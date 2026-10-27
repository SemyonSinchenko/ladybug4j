# Design

## Context

See `proposal.md` for motivation. The contract is the `processor/pipeline-runtime` spec delta.

**Current Ladybug4j state (stages 05–18):**
- **`:processor`** implements `ResultSet` (chunks, multiplicity, checked `tupleCount`), `ResultSetPool`/`PooledResult` (bounded, generation-checked reuse), and `ExpressionMapper`. Its placeholders are empty marker interfaces: `PhysicalOperator`, `PhysicalPlan`, `PhysicalMapper`, `Pipeline`, `Task`, `OperatorLocalState`, and `OperatorSharedState`. `PhysicalOperatorKind` is a stable-code classification: CSR_EXPANSION, INDEX_LOOKUP, HASH, AGGREGATE, SORT, STORAGE_ACCESS.
  - The Gradle build depends on `common`, `binder`, `function`, `planner`, and `expression`.
  - The edge table also allows `catalog`, `graph`, `storage`, and `transaction`, but **not `optimizer`**.
- **`:transaction`** has only placeholders: `Transaction`, `Snapshot`, and `Mvcc`. The real snapshot today is `storage.ReadSnapshot`. `PageFile.acquireReadSnapshot()` runs `PendingWalArtifacts.requireClean` once and returns the token that scans, counts, and index open require.
- **`:main`.** `Database`, `Connection`, `PreparedStatement`, and `QueryResult` are empty placeholders. No class opens a database directory. The test `OptimizerFixtureDatabase` shows the sequence:
  1. `PageFile.open`, then `DatabaseHeader.decode`;
  2. `CatalogReader.readSnapshot`, then `StorageMetadataReader.read`;
  3. `NodeTable.open` and `RelGroup.open`;
  4. `IndexStore.open`.
- **Reference interpreter.** The only executing interpreter is the test-only `LogicalPlanInterpreter` in `:main`. It works row by row over an `InMemoryGraph` that is hand-built or seeded, not read from storage. It ignores factorization.
- **Storage read APIs.**
  - `NodeTable.scan(snapshot, columnIds, predicates, semiMask, governor, scope)` returns a `NodeTableScanState`. Its `next(DataChunk)` walks **all node groups sequentially**, and there is no public range or morsel entry point.
  - `RelTable.scan(...)` returns a `RelTableScanState`. `init(ValueVector bound)` captures the bound IDs and their selection. `next(DataChunk)` returns the number of child rows or `-1`, resumes inside a long adjacency list, and installs packed slices.
  - `NodeTable.lookupPrimaryKey` and `IndexStore.accessPath` report `NATIVE` or `REBUILT`.
  - Scan states own worker-local `PageFrames` and `ScanMetrics`.
- **Optimizer output.** `Optimizer.optimize(BoundStatement, Optional<PlannerStatistics>, snapshotId)` returns an `OptimizedPlan(LogicalPlan, OptimizerTrace)`. The plan is validated at `Checkpoint.PHYSICAL_MAPPING`, uses pre-order operator IDs, and carries per-ID `PlanEstimates`.
  - The 19 representable logical operators are listed in `PlanValidator.REPRESENTABLE`.
  - A primary-key lookup is `ScanNodeTable(PRIMARY_KEY_SCAN)` with an `IndexAccessMode`.
  - Top-k is `OrderBy` with skip/limit.
- **Scheduling, cancellation, profiling.** There is no executor, cancellation token, or profiler in main code. Cancellation exists only in tests and as `BooleanSupplier` parameters. Metrics types are `MemoryMetrics` (with `CopyReason` DECODE/COMPACT/INTEROP/SPILL/GROW), `ScanMetrics`, and `IndexMetrics`.
- **Fixtures.** `fixtures/native-v47/optimizer/benchmark-small-db` is a benchmark-schema database with 250 Person, 400 Comment, and so on. It was built by native `v0.21.1` (seed 170017). No q01–q30 result rows are recorded anywhere.

**Native facts at `v0.21.1`** (task 1.1 re-cites each one with path and line in `fixtures/native-v47/pipeline/pipeline-fixture-manifest.json`):
- **Mapping** (`processor/map/plan_mapper.cpp:27-64`).
  - The plan is mapped root first through one `switch`. A non-sink root is wrapped in a `ResultCollector`.
  - Operator IDs come from a counter.
  - `DataPos` is `(dataChunkPos, valueVectorPos)` taken from the logical schema.
  - Only sinks hold a `ResultSetDescriptor`, which has one chunk descriptor per factorization group (`isSingleState`).
- **Operator base** (`physical_operator.cpp`).
  - `getNextTuple` checks `interrupted()` on every call and times `getNextTuplesInternal`.
  - `initGlobalState`, `initLocalState`, and `finalize` recurse through `children[0]` only, and stop at a source.
  - Each thread gets a per-thread `copy()`.
  - Metrics are kept per copy and summed. Self time subtracts `children[0]` only.
- **Pipelines** (`processor.cpp:83-117`).
  - A pipeline is cut **only** at `isSink()`. Children are decomposed right to left.
  - A non-parallel operator on the `children[0]` path makes its task single-threaded.
  - Aggregate and order-by map to Scan → Finalize → Sink chains, which gives three tasks.
- **Tasks** (`processor_task.cpp`, `task_scheduler.cpp`, `task.h`).
  - Global init runs once, under the task lock.
  - Each worker copies the sink pipeline and gets its `ResultSet` from a pool.
  - The last finisher calls `finalize` on the prototype sink, once, and only if there was no error.
  - Dependencies run depth-first and serially.
  - Only the first exception is kept. The waiter interrupts the query on an error or timeout and rethrows.
  - No new thread may register once any thread has finished.
- **Morsels** (`scan_node_table.cpp:19,54-194`).
  - One committed node group is one morsel.
  - If there are fewer groups than threads, groups are split into ranges aligned to `CHUNKED_NODE_GROUP_CAPACITY`, aiming at `MORSELS_PER_THREAD_TARGET = 8`.
  - Tables are visited in order.
  - The operator returns only non-empty batches.
  - An FTable scan hands out `[next, next+min(morselSize, remaining))`, with `morselSize = hasUnflatCol ? 1 : 2048`.
- **Extend** (`scan_rel_table.cpp:269-310`) drains the current bound batch before pulling the next one, and skips batches that end up empty. When the scan has no node properties, it is fused into a source-mode `ScanRelTable` that is **not parallel** (`scan_rel_table.h:94`).
- **Flatten** (`flatten.cpp:16-32`).
  - It saves the child's selection and installs a one-position selection, `prev[currentIdx++]`, marked FLAT.
  - It restores the selection and pulls the child again when the group is exhausted.
  - It assumes the child never returns an empty batch.
- **Limit and Skip** (`limit.cpp`, `skip.cpp`).
  - They share an atomic counter, `fetch_add` per batch, and truncate the overshooting batch.
  - Limit stops only its own thread.
  - `MultiplicityReducer` re-emits a batch `multiplicity` times with multiplicity 1.
- **ResultCollector** (`result_collector.cpp:40-58`) appends `multiplicity` copies into a thread-local `FactorizedTable`, then merges it into the shared table under a mutex.
- **Primary-key scan.** `PrimaryKeyScanNodeTable` is not parallel and returns at most one row.
- **Profiler** (`profiler.h`, `metric.cpp`) uses mutex-registered metrics that do nothing unless PROFILE is on. It reports `TotalTime`, `ExecutionTime`, and `NumOutputTuples`.

## Goals / Non-Goals

**Goals:**
- An execution runtime whose operator, pipeline, task, and state boundaries follow native `v0.21.1`, so that stages 20–22 add sinks and operators without restructuring.
- Parallel, morsel-driven execution of the benchmark's streaming fragments over the native fixture database. The only reference is scalar evaluation.
- Clean ownership: every lease, pin, snapshot, and worker is accounted for on success, failure, cancellation, and timeout.

**Non-Goals:**
- Hash join build/probe and semi-mask production (stage 20). Distinct, aggregates, top-k, existence, and rel-table count (stage 22). Generated stages (stage 21). The shell and harness protocol (stage 23).
- Native's source-mode extend fusion and its single-threaded fallback (D7).
- Running independent sibling pipelines concurrently. Dependencies run serially, as in native.
- PROFILE or `EXPLAIN PHYSICAL` as Cypher statements. The profile and explanation are Java API outputs only.
- Spilling, exchanges, and partitioned sinks.

## Decisions

### D1. Module placement

- **`:processor`** (adds `catalog`, `storage`, and `transaction` Gradle dependencies; the edge table is unchanged):
  - the mapper (D3), the operators (D5–D8), the pipeline and task structure (D4), the scheduler (D9), `ExecutionContext` (D10), the result collector, and the result (D11), and the profiler (D12).
  - `optimizer` stays out of reach. The mapper consumes a `planner.LogicalPlan` that the caller has already optimized.
- **`:transaction`:** `Transaction` gains a read-only implementation, `ReadOnlyTransaction`, which holds one `storage.ReadSnapshot`. `Snapshot` becomes that read view. Write behaviour, `Mvcc`, commit, and rollback keep their placeholder diagnostics (D13).
- **`:storage`:** a node-group range entry point on `NodeTableScanState` (D6). This is the only storage change.
- **`:main`:** a narrow read-only `Database`, `Connection`, `PreparedStatement`, and `QueryResult` (D14). They run the existing parse → bind → plan → optimize stages, then map and execute. The stage-23 shell builds on them.

*Alternative:* put the scheduler in `:common` (native has `common/task_system`). Rejected for now: its only clients are processor tasks, and `:common` would need `Task` callbacks that refer to processor types. Moving it later is a package move.

### D2. Operator model: immutable prototype, worker-local instance

Native copies the operator tree per thread with `copy()`. In Java the shareable and the mutable parts are split explicitly:

```java
public sealed interface PhysicalOperator permits /* one final class per operator */ {
  int id();                                   // mapper counter, stable
  PhysicalOperatorType type();                // native enum subset
  List<PhysicalOperator> children();          // children[0] is the pipeline input
  boolean isSource();
  boolean isSink();
  OperatorSharedState createSharedState(ExecutionContext ctx);         // may be NONE
  OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child);
}

public interface OperatorLocalState extends AutoCloseable {
  boolean getNextTuple();     // native getNextTuple; false = exhausted
  void close();               // idempotent
}
```

- **Prototypes** are immutable, cache their hash code, and hold only configuration: `DataPos` values, column IDs, expression descriptions, table handles, and limits.
- **`OperatorSharedState`** is created once per execution, in operator-ID order, before the pipeline's first worker starts. Examples are morsel dispensers, limit counters, and sink shared tables. It is stored in an array indexed by operator ID inside `ExecutionContext`, never in the prototype.
- **`OperatorLocalState`** is the executable per-worker instance, built bottom-up from the source to the sink. A streaming instance holds a final reference to its child instance and pulls from it, as native `children[0]->getNextTuple()` does. Each `getNextTuple` call:
  - checks the worker's cancellation flag;
  - updates worker-local counters (D12).
- **`Sink`** is a local-state subtype with `execute()` (pull the child until it is exhausted, consume each batch) and `combine()` (merge into the shared state). Its shared state has `finalize()`, which D4 calls once.

`PhysicalOperatorType` mirrors the native `PhysicalOperatorType` names for the operators this stage maps, including the deferred ones. The existing `PhysicalOperatorKind` stays as a coarse classification used by later stages' explain output.

*Alternative:* keep native's single mutable class with `copy()`. Rejected: it would mix plan configuration with per-execution state, and a prepared plan must be executable repeatedly (spec: repeated execution).

### D3. Physical mapper

`PhysicalMapper.map(LogicalPlan plan, StorageView storage, MapOptions options)` returns a `PhysicalPlan`.

- `StorageView` is the catalog plus open node and rel tables and the index store.
- The plan is mapped root first, through one `switch` over `LogicalOperator` records.
- IDs come from a counter in visiting order, so they are deterministic (spec: deterministic mapping).
- `DataPos` values come from `Schema.groupPos(expression)` and the position within the group.
- Every sink gets a `ResultSetDescriptor`: one chunk descriptor per factorization group, with a flat/single-state flag and vector layouts derived from the expressions' physical types. Native attaches it to sinks, and so does Java.

Mapping table (the implemented rows are spec "Implemented physical operators"):

| Logical | Physical | Status |
|---|---|---|
| `ScanNodeTable(SCAN)` | `ScanNodeTable` source (D6) | implemented |
| `ScanNodeTable(PRIMARY_KEY_SCAN)` | `PrimaryKeyScanNodeTable` source | implemented |
| `ScanNodeTable(SECONDARY_INDEX_SCAN)` | `SecondaryIndexScan` | placeholder `LBJ-processor-secondary-index-scan` |
| `Extend` | `ScanRelTable` streaming operator (D7) | implemented |
| `NodeLabelFilter`, `Filter` | `NodeLabelFilter`, `Filter` | implemented |
| `Projection` | `Projection` | implemented |
| `Flatten` | `Flatten` (D8) | implemented |
| `Limit` | `Skip` then `Limit`, with shared counters | implemented |
| `MultiplicityReducer` | `MultiplicityReducer` | implemented |
| `DummyScan`, `EmptyResult` | one-row flat source, empty source | implemented |
| `Accumulate(REGULAR)`, flat columns only | `ResultCollector` sink plus `FactorizedTableScan` source | implemented |
| `Accumulate` with an unflat column, or a non-regular type | — | placeholder `LBJ-processor-accumulate-factorized` |
| `HashJoin` | `HashJoinBuild`/`HashJoinProbe` | placeholder `LBJ-processor-hash-join` (stage 20) |
| `SemiMasker` | `SemiMasker` | placeholder `LBJ-processor-semi-masker` (stage 20) |
| `Intersect` | `IntersectBuild`/`Intersect` | placeholder `LBJ-processor-intersect` |
| `CrossProduct` | `CrossProduct` | placeholder `LBJ-processor-cross-product` |
| `Aggregate`, `Distinct`, `OrderBy` | native Scan → Finalize → Sink chains | placeholders `LBJ-processor-aggregate`, `-distinct`, `-order-by` (stage 22) |
| `CountRelTable` | `CountRelTable` | placeholder `LBJ-processor-count-rel-table` (stage 22) |

**Placeholder classes and failure order.**
- A deferred operator is a real public class with its native name and its support entry, as stage 18 did for placeholder evaluator families. `ContractCoverage` needs a public type per entry.
- Mapping visits the whole tree before it constructs anything. The first deferred operator in pre-order throws `UnsupportedFeatureException`. Mapping holds no snapshot and no governor reservation, so the spec's "before side effects" holds trivially.

**Pushed predicates.**
- `ScanNodeTable` pushed predicates become storage `ColumnPredicateSet`s where storage supports the predicate shape.
- `Extend` pushed predicates, and any node predicate that storage cannot take, become a `Filter` placed directly after the operator in the same pipeline. The result is the same; the profile reports the placement.

**Index access mode.** For a primary-key scan, the mapper asks `IndexStore.accessPath` whether the planned `IndexAccessMode` is available. If it is not, mapping fails (spec: unknown planned access mode).

**`EXPLAIN` output.** `PhysicalPlan.explain()` renders operators with IDs, pipelines with dependencies, and the boundary kinds of D4. Golden files pin it for the benchmark fragments.

### D4. Pipelines, tasks, and boundaries

- **Pipelines.** `PhysicalPlan` holds the operator tree and the `Pipeline` list in dependency order. A `Pipeline` is `(id, source, streaming operators, sink, dependencies)`.
- **Cuts.** Decomposition follows native `decomposePlanIntoTask`: start at the root sink and walk `children[0]`, cutting at every sink. Side children (an accumulate under a table scan) become dependency pipelines, visited right to left.
- **Boundary kinds** are separate fields (spec: distinct boundary kinds):
  - *Pipeline boundary*: the cuts above.
  - *Physical-operator boundary*: every operator.
  - *Generated-block region*: a maximal run of adjacent `Filter` and `Projection` operators. Each region is recorded as an `ExpressionStage` region with its operator IDs, its input `DataPos`s, and its output `DataPos`s. `ScanRelTable`, `Flatten`, limits, sources, and sinks always end a region.
  - Stage 21 replaces a region's local states with a `CompiledStage` without touching the pipeline.
- **CSR cuts.** No stage-19 mapping cuts a pipeline at CSR, because source-mode extend is not reproduced (D7). The boundary kinds still keep "CSR is a visible operator" separate from "CSR cuts a pipeline", so a later CSR source can add a cut.
- **Execution of one `Task` (one pipeline):**
  1. Create the shared states of the pipeline's operators.
  2. Start `min(maxThreads, source.maxParallelism())` workers. A primary-key scan and a dummy scan have parallelism 1.
  3. Each worker builds its local chain, runs `sink.execute()`, then `sink.combine()`. Every worker closes its chain in a `finally` block.
  4. After every worker has been joined and none has failed, the coordinating thread calls the sink shared state's `finalize()` exactly once.
  5. Dependent tasks start only after `finalize` returns (spec: dependency order).
- **Happens-before.** It comes from the join: the futures' completion, then the coordinator's read. There is no lock-based handoff.

### D5. Batches, result sets, and reuse

- **One result set per worker per pipeline.** Each worker acquires a `PooledResult` from a per-worker `ResultSetPool` whose shape comes from the pipeline sink's descriptor. The result set is held for the whole task and reused for every batch (spec: bounded reuse).
- **Writing vectors.**
  - A source writes into the chunk vectors at its `DataPos`s.
  - A storage scan whose state fixes its own vector layouts gets them adopted into the descriptor's slots once, at local-state creation.
  - Expression evaluators are created once per worker from the stage-18 descriptions over `resultSet.chunks()`. A `Projection` evaluator's result vector is installed at the output `DataPos` once. Evaluators reuse their buffers per batch.
- **Selection and factorization.**
  - Filters refine selections in place through `ExpressionEvaluator.select`.
  - Operators never compact. Multiplicity flows through `ResultSet.multiplicity`.
  - Packed slices installed by `RelTableScanState` stay on the chunk until the next extend batch overwrites them.
- **Per-batch budget.** In steady state:
  - No heap array, no native allocation, and no `Arena`. A flat input is read through the shell objects already created.
  - Each operator gets an allocation-budget test, with the documented shell constant from `ResultSetPool.acquireShellBudgetBytes` and the stage-18 evaluator constant.

### D6. Node scan morsels

**Storage change.** `NodeTable.scan` gains a `NodeTableScanState.openRange(long startOffset, long endOffset)`.
- It positions the state at an offset range inside one node group. The range must be aligned to the chunked-node-group capacity; the end may be the table end.
- `next` then emits only that range.
- The existing sequential path becomes "open the whole table".
- Bounds and alignment are checked when the range is opened. The decode loop is unchanged, so the stage-16 page-reuse and allocation tests still apply.

**`NodeScanMorsels` shared state (per scan operator):**
- At `createSharedState`, it computes each table's committed node-group count from storage metadata.
- If a table has fewer groups than `maxThreads`, it splits that table's groups into aligned sub-ranges, targeting 8 morsels per thread, as native `MORSELS_PER_THREAD_TARGET` does. The decision is per table, as in native.
- `next()` hands out `(tableIndex, start, end)` through one `AtomicLong` cursor over a precomputed morsel array. The array is bounded by group count × split factor, which is plan-time bounded per table.
- Tables are visited in plan order.

**Worker side.**
- A worker opens one `NodeTableScanState` per table, lazily, the first time it gets a morsel of that table, and reuses it for every later morsel of that table. The output vectors are sized from `NodeTable.scanVectorLayouts`, so a worker that never gets a morsel opens no scan state.
- The worker emits only non-empty batches: native returns only when `outputSize > 0`.
- Visibility and pushed predicates are applied by the scan state, as in stage 07.

**Coverage tests** compare offsets produced across workers against the visible-offset set, for 1, 2, and 8 workers, over a multi-group fixture, a partial last group, and a table with fewer groups than workers (spec: exact-once coverage).

**Other sources.**
- `PrimaryKeyScanNodeTable` has one morsel, emits at most one flat row, and reports the `IndexAccessMode` used.
- `FactorizedTableScan` hands out row ranges of up to 2048 rows from the finalized accumulated table.

### D7. Extend (`ScanRelTable`)

**Local state.**
- One `RelTableScanState` per (rel table, direction) pair in the plan. `BOTH` is forward then backward per bound batch, as native's multi-direction scan does.
- It keeps the bound-node `ValueVector` and its selection from the child.

**`getNextTuple` loop** (native `scan_rel_table.cpp:269-310`):
1. Drain the current scan state into the output chunk. `next` returns the child count and resumes inside an adjacency list longer than the batch (spec: continuation).
2. When every direction is exhausted, pull the child and `init` again.
3. Skip bound batches that produce zero rows.

**Factorization.** The neighbour and rel-property group is unflat, and packed slices preserve the parent mapping. The bound group must be flat or packed, which is the planner's rule.

**Source-mode fusion is not reproduced.** For an extend over a property-less scan, native fuses into a non-parallel source-mode scan. Ladybug4j keeps a `ScanNodeTable(_ID only) → ScanRelTable` pair, which is parallel by node morsel. This is an execution-policy divergence with identical results. The cost is decoding the ID column, and the stage-16 path makes that cheap.

**Profile.** Expansions, parents served, and pages come from `ScanMetrics`, merged per worker.

### D8. Flatten, limit, and multiplicity

- **Flatten** follows native.
  - It saves the child's selection into a reusable `SelectionVector` shell and installs a one-position indexed selection on the same row domain, marked `FLAT`.
  - It emits `prev[currentIdx++]` until the group is exhausted, then restores the selection and pulls the child again.
  - No vector data is copied. `flattenedRows` counts outputs.
  - Because sources and extend never emit empty batches, Flatten does not loop on empty input. It asserts this instead, as an invariant error.
- **Skip and Limit** share an `AtomicLong` in the shared state. They do one `getAndAdd(tupleCount)` per batch, and truncate the overshooting batch by shrinking the selection of `dataChunkToSelectPos` through the selection writer.
  - Limit stops only its own worker, as native does. The shared counter still makes the row total exact (spec: shared limit).
  - Per-batch atomics are allowed: this is not a per-row operation.
- **MultiplicityReducer** re-emits the batch `multiplicity` times with multiplicity 1.

### D9. Task scheduler

`TaskScheduler` is owned by `Database` (D14):
- It has a fixed pool of `maxThreads` platform daemon threads, named `ladybug4j-worker-N`, created at open.
- It is closed at database close with a bounded join.
- `QueryProcessor.execute(PhysicalPlan, ExecutionContext)`:
  - runs the pipelines in dependency order, depth-first and serially, as native does;
  - for each pipeline, submits one worker job per worker slot and waits on their futures with the remaining query deadline.
- The calling thread coordinates and finalizes but does not run worker jobs, matching native.
- Late joining is moot: all jobs of a task are submitted together.

**Errors:**
- `ExecutionContext.fail(Throwable, operatorId)` keeps only the first error (CAS) and raises the cancellation flag.
- The coordinator waits for every future to finish, each wait bounded by the deadline.
- If the workers do not all stop within one `joinTimeout` after cancellation, execution fails with `ExecutionTimeoutException`, which names the pipeline. The window is one per task, not per worker. An earlier first error is attached to it as suppressed.
- The remaining workers are then interrupted and abandoned, not waited on. Their buffers live in shared arenas, so closing the shared states and scopes under them makes a later access fail rather than touch released memory, and the query scope's closure reports their leases. That leak report is attached to the execution's failure as suppressed and never replaces it.
- Failures of shared-state creation, job submission, and finalize are wrapped in `QueryExecutionException` with their operator and pipeline IDs, like worker failures. An interrupt of the coordinating thread becomes a cancellation; the interrupt flag is restored when the task returns, so the join does not spin.
- Closing the scheduler cancels queued worker jobs; their coordinators fail with the cancellation diagnostic.
- The rethrown error is the original exception, wrapped in `QueryExecutionException` with the operator ID and the pipeline ID.

**Timeouts.** `ExecutionOptions(maxThreads, queryTimeout, joinTimeout)` has finite defaults: available processors, 10 minutes, and 30 seconds. Every `Future.get`, `awaitTermination`, and queue poll uses them.

*Alternative:* virtual threads or `ForkJoinPool`. Rejected: worker count must be exact and bounded for per-worker pools and memory credits, and morsel workers are CPU-bound, so they gain nothing from virtual threads.

### D10. Execution context, cancellation, and cleanup

- **`ExecutionContext` (one per execution):**
  - the `ReadOnlyTransaction` (snapshot), the query `MemoryGovernor` and `MemoryScope`, the shared-state array, the first error, and a `volatile boolean cancelled`;
  - `cancel()` is also exposed for external cancellation through `QueryResult`/`Connection.interrupt` (D14).
- **`WorkerContext` (per worker per task):**
  - a child `MemoryScope` (`WORKER`), a worker memory credit, the result-set pool, and the primitive profile counters;
  - a cached `cancelled` check.
- **Cancellation checks.** Operators check cancellation once per `getNextTuple` and once per morsel acquisition, both batch-level. Kernels already take the stage-18 between-batch checks.
- **Cleanup order** (every path):
  1. local states, sink to source;
  2. the worker's pooled results and pool;
  3. the worker scope;
  4. after all tasks: shared states, then the snapshot.
- Each `close` is idempotent. A failure path closes everything it opened before rethrowing. Scope closure reports outstanding non-result leases as leaks (spec: cleanup on every path).

### D11. Result collector and query result

- **`ResultCollector`** (sink) appends each batch into a worker-local `CollectedTable`:
  - fixed-width and internal-ID columns are off-heap SoA buffers;
  - strings are offsets plus data in the Arrow layout;
  - validity uses Arrow polarity.
- **Flattening.** Appending expands the factorized tuple, which is the cross product of the unflat groups' selected rows, times `multiplicity`. Every expanded row is counted as `flattenedRows`, and copied bytes as a new `CopyReason.RESULT`. This is the only flattening sink in this stage. It is required by the flat-row client boundary and matches native `FactorizedTable` append into flat columns.
- **Growth** is geometric, under the governor, inside the sink scope.
- **`combine`** moves the local table's buffers into the shared state's list, ordered by worker. **`finalize`** fixes the order:
  - with one worker it is morsel order, then batch order (spec: single-worker determinism);
  - with N workers no order is promised.
- **Accumulate** uses the same table with a `FactorizedTableScan` source.
- **Result transfer.** At success, the shared collected table's owners move to the result scope with `MemoryScope.transferToResult`. `QueryResult` then owns them until `close()`, and the query scope closes immediately (spec: result outlives execution).
- **Row access** is by column, with typed accessors. `String` is created only in the `getString` API call.

### D12. Profiler

**Collection.**
- `OperatorProfile` is worker-local and holds a `long[]` per operator ID for the metric set in the spec.
- Wall time uses `System.nanoTime` around `getNextTuple`, minus child time, as native self time does. CPU time uses `ThreadMXBean.getCurrentThreadCpuTime` once per morsel, not per batch.
- Storage counters come from merging `ScanMetrics` and `IndexMetrics` at worker end.
- SIMD rows are 0 and scalar rows equal the evaluated selected rows, until stage 21.

**Merging.** Workers merge into a `QueryProfile` once, after they are joined, so there is no contention.

**Per pipeline.** Each pipeline reports wall time, CPU time summed over its workers, its own governor memory peak (`MemoryMetrics.startHighWaterWindow` at task start), and every operator counter summed over its operators (`QueryProfile.pipelineTotal`). CPU time and memory are per pipeline only: a per-operator CPU clock read would cost more than the batch it measures, and the governor is shared by every operator.

**Exposure.** `QueryResult.profile()` returns it, and `QueryProfile.render(PhysicalPlan)` prints it next to the explain tree.

**Cost.** Profiling is always on: counters are a few primitive adds per batch. An allocation-budget test checks that profiling does not change the per-batch budget.

### D13. Transaction contracts

- **`ReadOnlyTransaction implements Transaction`.**
  - `open(PageFile)` calls `acquireReadSnapshot()`, and so refuses pending WAL and shadow artifacts with the stage-16 diagnostic.
  - It exposes `snapshot()`.
  - `close()` releases it idempotently.
  - `commit()` keeps the `LBJ-transaction-write-behavior` placeholder failure.
- **`Snapshot`** is the read view handed to scans.
- **Still placeholders:** a write transaction factory, `Mvcc`, and rollback, each with a stable ID.
- **Visibility** continues to be committed-only selection from stage 07.

### D14. Read-only main API

- **`Database.open(Path dir, DatabaseOptions)`:**
  - follows the `OptimizerFixtureDatabase` sequence;
  - validates the header and platform (stage 03) and starts the scheduler;
  - opens nothing for writing.
- **`Connection.prepare(String)`** returns a `PreparedStatement` by parsing, binding, planning, optimizing with collected statistics, and mapping. Prepare fails with the mapper's stable diagnostic for deferred operators.
- **`execute()`:**
  - opens a `ReadOnlyTransaction`, runs `QueryProcessor`, and returns a `QueryResult`;
  - is the only place the `optimizer` and `processor` modules meet.
- **`Connection.interrupt()`** cancels the running execution. A connection runs one execution at a time and rejects a concurrent second one.
- **`Database.close()`** cancels running executions before it stops the workers, then closes the index store, the file, and the scope, each even if an earlier close failed.

This covers the stage-01 Q1 shape for streaming queries. The support matrix marks `Database`, `Connection`, `PreparedStatement`, and `QueryResult` `PARTIAL`, with the scope "read-only, streaming operators; hash join and blocking operators unsupported".

### D15. Reference checks and fixtures

**Fragment extraction (test, `:main`).**
- For each of the 30 optimized benchmark plans, take every maximal subtree whose operators are all implemented: stop at, and exclude, any deferred operator.
- Root each subtree with a result collector over the subtree root's schema expressions.
- Record the subtree list as a golden, so it is visible when the optimizer changes the fragments.

**Reference interpreter.** A test loader builds an `InMemoryGraph` from `benchmark-small-db`:
- it reads every node and rel table once through the stage-07 and stage-09 scans, with no stage-19 code;
- it runs `LogicalPlanInterpreter` on the same fragment;
- results are compared as multisets of typed rows, with one worker and with 4 workers.

**Native oracle.** `tools/generate-pipeline-fixtures.py` uses the released `liblbug` `v0.21.1` through `ctypes`, with a timeout on every call. Exact projected values matter, but text does not, so it follows the stage-18 runner. It:
1. copies `benchmark-small-db` to a temporary directory;
2. runs a fixed list of hash-join-free queries: single-table filters, primary-key lookups, one- and two-hop expansions returning neighbour internal IDs, `LIMIT`, and both-direction `KNOWS`;
3. records canonical sorted result rows with the asset URL and SHA-256 in `fixtures/native-v47/pipeline/pipeline-fixture-manifest.json`.

A test asserts that each listed query maps without a deferred operator, so the list cannot silently drift into hash-join plans. `--check-offline` runs in Gradle `check`, and `--check` reruns the oracle.

**Other tests.** Coverage, dependency, finalize, high-degree continuation, failure, cancellation, timeout, balance, and allocation tests:
- use `benchmark-small-db`, and `fixtures/native-v47/csr-scan/csr-scan-db` for high-degree continuation, because its adjacency lists have degrees 2047, 2048, and 2049 around the 2048-row batch;
- use test-only sinks and operators in `:processor` test fixtures: a counting sink, a failing operator triggered at batch *k*, and a blocking operator that ignores cancellation, for the timeout test.

## Risks / Trade-offs

- [The reference interpreter reads its graph through the same stage-07 and stage-09 storage decoders.] → Those decoders are fixture-tested against native separately. The native-oracle queries (D15) check the whole path, decoders included.
- [The result collector flattens factorized output.] → It is the client boundary, it is counted, and it matches native. Stage 22 sinks consume factorized input directly. Peak result memory is bounded by the governor.
- [Not reproducing source-mode extend adds an ID-column decode.] → It is measured in the profile. If stage 24 shows a cost, a fused CSR source can be added behind the same boundary model (D4).
- [Serial dependency execution leaves cores idle on wide plans.] → It is native behaviour. Stage-19 plans have at most one dependency chain, and concurrency can be added later in `QueryProcessor` alone.
- [Platform worker threads that ignore cancellation could outlive a query.] → A finite join timeout produces a deterministic error. The test-only blocking operator pins this behaviour. Production operators check per batch.
- [Accumulate with factorized columns is a placeholder.] → No stage-19 or benchmark fragment needs it. Stage 20's SIP shapes will reveal whether it is required, and that stage then implements it.
- [Always-on profiling has a cost.] → It is a few primitive adds per batch and one CPU-time read per morsel, verified by the allocation-budget test and a focused JMH smoke run.

## Migration Plan

Not applicable. Internal APIs change in the same change:
- the processor marker interfaces gain bodies;
- `NodeTableScanState` gains `openRange`, and its sequential path is re-expressed through it;
- the `:main` placeholders become `PARTIAL` implementations;
- `support-matrix.json`, `build-manifest.json`, `docs/architecture-map.md`, `OwnershipMetadataTest`, and the placeholder audit are updated together.

## Implementation notes

### Native fact corrections (task 1.1)

All facts of the Context section are re-cited, with path, line, and text, in `fixtures/native-v47/pipeline/pipeline-fixture-manifest.json` (`nativeFacts`, 64 entries). `python3 tools/generate-pipeline-fixtures.py --check` re-locates every line at `v0.21.1`; `--check-offline` runs in Gradle `check` as `checkPipelineFixtures`. Verification sharpened four statements:

- **Operator IDs are post-order.** `getOperatorID()` runs after `mapOperator(child)` (`map_filter.cpp`), so children are numbered before parents and the root result collector takes the last ID. D3's "IDs in visiting order" is implemented as this post-order counter.
- **Primary-key scans iterate tables.** Native `PrimaryKeyScanNodeTable` hands out one table per call through a cursor, so a multi-table lookup can return one row per table. Ladybug4j maps single-table lookups only (multi-table fails with `LBJ-processor-primary-key-scan-node-table`); every benchmark lookup is single-table.
- **Aggregate is a three-operator chain only for hash aggregates.** `map_aggregate.cpp` builds `HashAggregate → HashAggregateFinalize → HashAggregateScan`; the cited line is the hash path. Simple aggregates have their own finalize. Both are stage-22 placeholders here.
- **Accumulate scans its collector as a child.** `map_accumulate.cpp` passes the result collector as the `FTableScan`'s child, which is how `decomposePlanIntoTask` makes it a dependency task. `FactorizedTableScan.children()` mirrors this.

### Deviations and refinements

- **Pushed predicates are hints.** `PlanValidator` requires a filter applying every pushed conjunct, so the mapper never adds a filter (D3's "becomes a Filter" is unnecessary). Node-scan hints become storage `ColumnPredicateSet`s only where storage reproduces the semantics exactly: `INT64`/`DATE` comparisons with a literal of the property's type and string equality. Extend hints are not pushed; the CSR scan takes no predicates.
- **Per-worker result sets.** `ResultSetPool` pairs one result shell with one chunk-pool slot, so it cannot express a multi-group result set. Each worker builds its result set once per task from the pipeline descriptor (`DataChunk.create` in its `WORKER` scope, single-state groups set flat) and reuses it for every batch. This keeps D5's bound: one result set per worker per pipeline, no per-batch allocation.
- **Scan slots.** Storage scan states fill vector slots `[0, k)` and reset the whole chunk, so the mapper checks that a scan's or extend's outputs are the prefix of its group in the sink schema. The optimized benchmark plans always satisfy this.
- **Computed projections.** An unflat result shares its group's row domain and is installed at its data position once. A result computed only from flat inputs is a one-row vector with its own single-value state; the mapper moves it to an operator-owned chunk after the schema groups, and the worker groups the evaluator's chunk there. `ExpressionEvaluator.ownedResultChunk()` was added to stage 18's evaluator contract for this; nothing is copied.
- **Projection multiplicity.** As native `Projection` does, groups leaving scope fold their selected sizes into the multiplicity.
- **Storage additions.** Besides `NodeTableScanState.openRange`, `NodeTable.numNodeGroups()`/`numRowsInNodeGroup(int)` expose the per-group row counts morsel planning needs (native `getNumTuplesInNodeGroup`). `RelTableScanState.vectorLayouts()` mirrors the node scan's accessor so extend output chunks can be built. A primary-key lookup with properties reads the aligned 2048-row window holding the found node through `openRange` and selects its row.
- **Planned index mode.** `IndexDescriptor.effectiveMode` is `SCAN` until first use; the mapper compares the planned mode with the loaded mode of an already used index, or else with the descriptor's `plannedMode`, and requires a selectable, non-placeholder index.
- **Copies.** `CopyReason.RESULT` was added to `common.memory` for collector appends and accumulated-table reads, with `MemoryMetrics.Snapshot.resultCopyBytes`.
- **Profile.** CPU time is read once at worker start and end (cheaper than per morsel; the same per-pipeline sum). Memory high-water is per pipeline, from the governor; storage counters merge from `ScanMetrics` at instance close.
- **Operator contract.** `PhysicalOperator` is a plain interface, not sealed, so processor tests can add failing, blocking, and counting operators; every production implementation is a final class with only final fields and a cached hash (`OperatorPrototypeTest`). Deferred contracts are public classes whose `reject` throws their stable diagnostic; the placeholder audit calls it.
- **API shape.** `PhysicalMapper.map(LogicalPlan, StorageView)` and `map(LogicalOperator, names, outputs, StorageView)` (for fragments); no `MapOptions`. `Database.open` takes the native database file (v0.21.1 stores one file), with `DatabaseOptions` (execution options and a per-query memory limit).
- **Oracle query shapes.** The stage-12 binder does not bind `id()` and the storage decoders do not read `TIMESTAMP` columns, so the native oracle queries identify neighbours through `INT64` relationship properties (`studyAt.classYear`, `workAt.workFrom`) and through bound-node properties repeated per edge (multiplicity), instead of neighbour internal IDs. Internal IDs are checked by the fragment-equivalence and coverage tests. `LIMIT` queries are deterministic because each fixture table is one node group, hence one morsel.
- **Accumulate.** The only benchmark accumulate (q30) has an unflat payload and maps to `LBJ-processor-accumulate-factorized`. The flat-column path is exercised by constructed plans (`PhysicalMappingTest`, `PipelineRuntimeTest`).

### Plan audit and fragments (tasks 1.2, 6.2)

The 30 optimized benchmark plans contain these variants, all in the D3 table (`golden/pipeline/benchmark-operator-variants.txt`): `SCAN_NODE_TABLE(SCAN|PRIMARY_KEY_SCAN)`, `EXTEND(FWD|BWD)`, `FILTER`, `FLATTEN`, `PROJECTION`, `LIMIT`, `MULTIPLICITY_REDUCER`, `ACCUMULATE(REGULAR, unflat)`, `HASH_JOIN(INNER)`, `SEMI_MASKER`, `INTERSECT`, `AGGREGATE`, `DISTINCT`, `ORDER_BY(TOP_K)`. The 71 maximal implemented fragments (`golden/pipeline/benchmark-fragments.txt`, with their explanations) equal the row reference interpreter with 1 and 4 workers; all 15 native-oracle queries equal native `v0.21.1` with 1 and 4 workers.

### Allocation budgets

Whole-pipeline budgets difference the worker threads' allocated bytes (`TaskScheduler.workerAllocatedBytes()`) between a small and a large input of the same plan shape, so per-task setup cancels, and assert no difference in native owner allocations. The documented allowance is `OperatorLocalState.BATCH_SHELL_BUDGET_BYTES` (1,024 bytes of view and segment shells per operator per batch). Measured locally: the CSR extend allocates 46 heap bytes per flattened bound batch; scan, filter, projection, flatten, label filter, and skip/limit stay within their operator-count budget for every selection form.

### JMH smoke (task 6.4)

- **Command:** `timeout 1500 ./gradlew :main:jmhSmoke --no-daemon` with the `ladybug4j.jmh` smoke options (1 fork, 2×1 s warmup, 3×1 s measurement, GC profiler), on the development container, JDK of the build.
- **Case:** `PipelineBenchmark.scanExtendResult`: one whole execution of the prepared `MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID` on `benchmark-small-db` per operation, including the transaction, shared states, worker result sets, and result transfer.
- **1 worker:** 278.5 ± 90.9 µs/op, 196,566 B/op. **4 workers:** 622 ± 674 µs/op, 699,425 B/op.
- The fixture is tiny (one morsel per table), so per-execution setup dominates and extra workers only add setup; this is a smoke measurement, not a benchmark conclusion. No full JMH suite, fuzz budget, or AWS benchmark was run.

### Verification follow-up

A verification pass before archiving found failure-path and coverage gaps. They were fixed in this change:

- The coordinator and join behaviour of D9 as now written: one join window per task, abandoned workers interrupted, the first error kept as suppressed on a join timeout, wrapped coordinator-side failures, no interrupt spin, and queued jobs cancelled at scheduler close.
- `Connection.execute` no longer lets a query-scope leak report replace the execution's failure, and closes the rows if the scope fails after a success.
- `Database.close` cancels running executions and closes every resource on every path (D14).
- Per-pipeline memory peak and counter totals in the profile (D12).
- Overflow-checked buffer sizes in `RowBuffer` growth. A vector its chunk rejects is closed (`VectorLayouts.install`), and the collector's sink scope is closed if its table cannot be built.
- Lazy node-scan opening (D6). A plan-sized `FactorizedTableScan` morsel array without per-range objects. A multiplicity-1 guard at the skip/limit boundary. The node label filter is marked `nodeLabels` in explain, since it ends expression regions.
- New tests: coordinator failure paths, staggered join, interrupted coordinator, scheduler close, closing the database during an execution, concurrent execution, scope-leak masking, exact extend batch counts without empty batches, zero compaction and interop copies for unflat neighbours, and per-batch and per-morsel cancellation checks.
