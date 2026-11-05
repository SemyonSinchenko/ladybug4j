# Design

## Context

See `proposal.md` for the motivation. The facts below are from the current tree and the `v0.22.1` checkout. They shape the approach.

**Execution today** (`processor`):
- `QueryProcessor.start` runs every non-root pipeline serially through `new Task(plan, p, ctx).run(scheduler)`, on the caller's (connection) thread. The root pipeline runs as a `StreamingTask` with no waiting coordinator.
- `Task.run` creates the shared states, then submits `pipeline.workerCount(...)` jobs to `TaskScheduler`. The scheduler is a fixed `ThreadPoolExecutor` with a FIFO `LinkedBlockingQueue` and `threads` prestarted daemon threads.
- The coordinator then awaits each future, bounded: `Task.await` uses the query deadline while running and one `joinTimeout` window after cancellation. On timeout it throws `ExecutionTimeoutException` and abandons jobs with `cancel(false)`, never interrupting them.
- No scheduler thread ever waits for another scheduler job. The only blocking on a pool thread is memory admission (`MemoryManager.waitAndAdmit`), which is bounded and ended by `cancelWaits()`.

**Cancellation and early completion:**
- Cancellation goes through `ExecutionContext.cancel()` and `recordFailure`. Workers call `WorkerContext.checkCancelled(operatorId)` once per `getNextTuple` and once per morsel.
- Early completion (change 46) uses `PipelineCompletion` (`completedThrough`, a monotonic CAS), reached through `WorkerContext.completedAt` and `completeAt`.

**Module edges** (`main/src/test/resources/dependency-edges.json`):
- `graph` may depend on `common`, `catalog` and `storage`. It may not depend on `processor`, `expression` or `function`.
- `processor` may depend on `graph`, but `processor/build.gradle.kts` does not declare that edge yet.
- `graph` currently holds only the placeholder interfaces `GraphEntry` and `GraphPath`, listed in `GraphContracts`. `GraphContractsTest` requires one support entry per public type. Every support entry needs exactly one row in `docs/not-for-humans/architecture-map.md` (`ArchitectureMapTest`).

**CSR access** (`storage`):
- `RelTableSource.scan(snapshot, direction, columnIds, mask, governor, scope)` returns a `RelTableScan`. Its contract is `init(ValueVector bound)`, then `next(DataChunk out)` until it returns -1, with `servedParentPositions()` and `prefixOffsets()` mapping children to bound positions.
- Column 0 is the neighbour internal ID. Internal IDs are SoA (`tableIdData`, `idOffsetData`).
- `ReadSnapshot` lives in `storage`, so `graph` can open scans itself. `InMemoryRelTable` (storage test fixtures) implements the same contract.

**Kernel ABI** (changes 105 and 107):
- The build-time kernels are `expression.Kernel` implementations. The interface is package-private; kernels are looked up by `GeneratedKernels.lookup`.
- They are reached from operators through `ExpressionEvaluators.create(predicate, chunks, governor, scope)` and `ExpressionEvaluator.select(chunk)`, exactly as `Filter` does. That call refines the chunk's selection in place, using the build-time kernels in `INTERPRETED` mode.
- Fused stages (`CompiledStage.run(StageFrame)`) attach through `RegionStage` and change 107's tiers.

**Memory:**
- Pools: `MemoryPool.EXECUTION`, through the per-query `MemoryGovernor`.
- Native buffers: `ScratchBuffers.allocate(bytes, governor, scope)`, or `MemoryOwner.allocate(...)` with a lease.
- Heap structures use `governor.reserve` followed by `commitReservation` or `abandonReservation`.

**Contract surface:** `common.contract.Limits` is human-owned. This change adds no constant there. Its constants live next to the code that uses them.

**Native recursive extend** (`ladybug` at `v0.22.1`):
- `RecursiveExtend` is a `Sink` that is also a source, with `isParallel() == false` (`src/include/processor/operator/recursive_extend.h:25-41`). The mapper wraps it in an aligned `FTableScan` (`src/processor/map/map_recursive_extend.cpp:68-69`), so it is never in the root pipeline.
- It runs one search per source node (`recursive_extend.cpp:286-327`), with `GDSUtils::runRecursiveJoinEdgeCompute` driving the levels (`gds_utils.cpp:106-122`).
- Sparse levels run inline on the calling thread (`gds_utils.cpp:43-46`). Dense levels go through `TaskScheduler::scheduleTaskAndWaitOrError(task, context, true)`, which launches a replacement worker thread so that the waiting thread does not consume a pool slot (`task_scheduler.cpp:59-99`).
- The sparse-to-dense switch is one-way. It happens when the next sparse frontier exceeds `sparse_frontier_threshold`, default 1000 (`client_config.h:51`; `gds_frontier.h:263-265`).
- Frontier morsels: `max(512, maxOffset / max(128, threads²))` (`frontier_morsel.cpp:13-32`).
- Walk semantics: `VarLenJoinsEdgeCompute` activates every neighbour every level, with no visited pruning (`variable_length_path.cpp:69-84`).
- Per-element relationship predicates are evaluated per scanned neighbour batch, inside the relationship scan, before the edge compute (`on_disk_graph.cpp:255-316`).

## Goals / Non-Goals

**Goals:**
- A scheduling model in which no scheduler thread waits for queued work, with a proof sketch and a test that saturates the pool.
- A frontier runtime in `graph` that 111 (variable-length), 136 (time-respecting) and 144 (shortest paths) can drive without changing it, other than adding policies.
- Deterministic levels, multiplicities and states for any worker count.
- Zero cost for unused hooks, and no per-node or per-edge objects.

**Non-Goals:**
- No Cypher binding, planning, mapping or physical recursive-extend operator. Change 111 adds them.
- No path tracking or path enumeration. Parents, backtracking and TRAIL/ACYCLIC checks come with change 111 (native checks them at output) and change 114.
- No (node, state)-keyed entries. Change 136 may add a keying policy; here a node has one entry per level.
- No generated (fused) edge-step stage. Change 134 and change 136 attach fused stages to the same hook.
- No algorithm API, no convergence loop, no projected graph (changes 200–203).
- No settings surface for the sparse threshold. It is a constructor argument with the native default, and tests use it as a seam.

## Decisions

### D1. Scheduling: the coordinator drives iterative pipelines; jobs never wait

**Chosen model.**
- An iterative operator is the only operator of a non-root pipeline, as in native. Its output goes to a shared state read by a dependent pipeline.
- `Task.run` sees that the pipeline's sink is an `IterativeSink`. It then does not submit `workerCount` long-lived jobs. Instead it calls `sink.iterate(LevelRunner)` on the coordinating caller thread, the same thread that today waits and finalizes.
- The iterative sink drives source runs and levels from that thread:
  - a **sparse** level (frontier at most the threshold) runs inline on the coordinator, with one worker slot;
  - a **dense** level runs as two dispatch rounds, *expand* and *apply* (D4). Each round is `LevelRunner.run(jobCount, job)`: it submits `jobCount` jobs to `TaskScheduler` and awaits them with exactly the bounded logic of `Task.await` (query deadline, one join window after cancellation, abandon without interrupt).
- The level-end step runs only on the coordinator after a round's join: swapping frontiers, the switch decision, reporting the level to the consumer, and stop checks.

**Deadlock argument.**
1. Every job submitted by `LevelRunner` runs a bounded amount of work: morsels until the round's morsel cursor is exhausted. It waits on nothing except bounded, cancellable memory admission. It never submits or awaits another job.
2. The only threads that wait for level jobs are coordinators. A coordinator is a caller (connection) thread, never a scheduler thread. `LevelRunner` checks this once per `iterate` through `TaskScheduler.isWorkerThread(Thread.currentThread())` and fails before submitting anything.
3. The scheduler queue is FIFO and its threads only run jobs that terminate. So every queued job eventually runs, whatever other queries are queued, and every coordinator's wait ends: with completion, the deadline, or the join timeout.

Saturation therefore only lengthens queues. It cannot form a wait cycle. This is the property native gets by launching a replacement thread per waiting driver. Here it comes from never letting a pool thread drive at all, and the thread count stays fixed as `TaskScheduler` requires.

**Alternatives rejected:**
- *Native's scheme (the driver waits on a pool thread and a replacement thread is spawned):* it breaks the fixed pool (worker credits, `workerAllocatedBytes`, thread names) and needs unbounded thread creation under concurrency.
- *Long-lived workers with a level barrier:* with `W` workers and fewer free threads, running workers block at the barrier while their siblings are queued behind other queries' blocked workers. Two queries on a two-thread pool deadlock. This is exactly the hazard the proposal names.
- *Continuation passing (the last finishing job submits the next level):* it is deadlock-free, but it needs a new completion latch instead of `Task.await`'s futures, it scatters the level-end step over pool threads, and it gains nothing while the driver is a non-root pipeline whose coordinator already exists.

**Cost.** A dense level costs two submit/join rounds, and a level is dense only above 1000 entries. Sparse levels cost no submission at all, as in native. The pipeline's `workerCount` is the maximum `jobCount` of a round.

**Cleanup ownership after a join timeout.** This follows the existing rules: `MemoryScope` Javadoc (a worker scope closes on another thread only after a join), and `QueryProcessor` Javadoc (after a join timeout, the shared states and the query scope close while abandoned workers may run; their buffers live in shared arenas, so a later access fails, and their scopes are reported by the query scope's closure).

Unlike a `Task` worker, a `LevelRunner` slot outlives one job: its scope, scans, neighbour chunk and outbox are reused across rounds. Ownership of each slot therefore moves explicitly through a per-slot `AtomicInteger` state, with values `IDLE`, `RUNNING`, `DONE` and `ABANDONED`:
- The coordinator sets `RUNNING` before it submits the slot's job.
- The job's `finally` CASes `RUNNING → DONE`. If the CAS fails because the slot is `ABANDONED`, the job owns the slot and closes the slot's resources and its `WORKER` scope itself, on its own thread, before it returns.
- After a successful join, the coordinator sets the slot back to `IDLE`, or closes it when the runner closes. The future's completion is the happens-before edge.
- On a join timeout, the coordinator calls `cancel(false)` and CASes each unjoined slot `RUNNING → ABANDONED`.
  - If the CAS succeeds, it never touches that slot again. Cleanup belongs to the job. If the job has not exited when production ends, the query scope's closure reaches the slot scope, which is its child. That closure closes the slot scope and reports its leases as leaked, exactly as it does today for an abandoned `Task` worker's scope (`MemoryScope.close` closes children first; see the `QueryProcessor` Javadoc).
  - That closure happens while the job may still run. This is the existing processor policy for abandoned workers, not a new exception. It is safe because every slot buffer is a `MemoryOwner` shared-arena buffer: the job's next access fails deterministically. Its own later close is a no-op, because `MemoryScope.close` is idempotent.
  - This change does not defer query-scope or shared-state closure until abandoned jobs exit. Doing so would give iterative pipelines a second cleanup policy, different from `Task`'s, and would hold the query's memory for an unbounded time after the execution has already failed.
  - If the CAS fails because the slot is `DONE`, the job has finished and the coordinator closes the slot normally. The CAS gives the happens-before edge.
  - A job cancelled while still queued never runs. Its slot is then `ABANDONED` with no owner. The query-scope closure, which runs after the coordinator returns, closes it; no thread can use it any more.
- `FrontierRuntime` and every other buffer that jobs borrow from the operator's shared state are not slot resources. They close with the shared state on the production-end path, like every other shared state after a join timeout. All of them are `MemoryOwner` shared-arena buffers, so an abandoned job's later access fails deterministically and never reads released memory.

`LevelRunner.close()` therefore closes only `IDLE` and `DONE` slots, and never an `ABANDONED` one. On every path without a timeout, all slots are joined and closed by the coordinator.

**Validation.** `Pipeline` construction, or the `PhysicalPlan` check, rejects an `IterativeSink` that is in the root pipeline or that is not the pipeline's only operator. This is the `Iterative pipelines` requirement.

### D2. Stop requests: `IterationControl`

`graph` cannot see `ExecutionContext`. It therefore defines a small interface, `IterationControl`, with `boolean stopRequested()`, and the processor implements it per worker slot:
- `stopRequested()` calls `checkCancelled(operatorId)`, which throws the cancellation error;
- it also returns true when `completedAt(pipelineIndex)` reports early completion of the iterative pipeline.

The runtime calls it before each level and each source run (on the coordinator), once per morsel, and once per neighbour batch (in jobs).

Early completion is set by the iterative sink itself through `completeAt`, when its consumer reports that a pushed-down limit has been reached (change 111 wires native `limitNum`). A stop by completion ends the run normally. The level in progress is discarded, and results already reported stay. A stop by cancellation propagates the thrown error through the round's join.

Per-check cost: `checkCancelled` is one volatile read. `completedAt` is one plain read of the completion int, as change 46 measured.

### D3. Frontier and per-node state layout (`graph`)

Everything below is off-heap, leased from `EXECUTION`, and sized once per execution from the node-table extents (`maxOffset + 1` per node table). Buffers are reused for every source run and level.

**Per node table:**
- `stamp`: a `long` per node, `epoch * STAMP_STRIDE + level`. It records which level of which run last activated the node, and it is used for deduplication when recording the next level. `epoch` increases per run, so nothing is cleared between runs.
- `visited` (first-visit only): a `long` per node, set to the run's epoch when the node is first activated. A contribution is pruned by `visited` only when the node's `stamp` is not the level being recorded (D4).
- `multiplicity[2]` (only when multiplicity is tracked): a `long` per node per parity. Level `L` reads `multiplicity[L & 1]` and writes `multiplicity[(L + 1) & 1]`. A value is valid only where the node's stamp matches.
- `state[2][k]` (only when `k > 0` slots): a `long` per node, per parity, per slot.
- `bitmap[2]`: dense-frontier bits, `ceil(n / 64)` words per parity.

**Per runtime:**
- `sparse[2]`: two entry lists in SoA (`int tableIndex[]`, `long offset[]`), each with capacity `threshold`. A list overflows into dense, and once dense the run stays dense, as in native.

The `stamp` array is what makes reset cheap. Bitmaps of the dense parity are cleared word by word by the apply jobs that own their range (D4). This gives the `Repeated runs reuse their buffers` bound: one pass over the bitmap words plus the touched entries.

**Alternatives rejected:**
- *Per-node bit atomics (`getAndBitwiseOr`) for the dense bitmap:* an atomic per edge in the inner loop is excluded by the hot-path rules.
- *A level-stamped int array as the only dense frontier:* it gives no word-at-a-time scan of active nodes.

### D4. Two-phase dense levels: expand into worker outboxes, apply by owned ranges

Concurrent edges can reach one target, so a target's multiplicity and state are read-modify-write. Native uses atomics. Here:

1. **Expand round.** Each job owns worker slot `j`. It claims frontier morsels from an atomic cursor, one claim per morsel. For each morsel it:
   - builds bound-ID batches of up to `Limits.DEFAULT_VECTOR_CAPACITY` active entries;
   - calls `init` on the slot's open `RelTableScan` for each step whose source table matches;
   - drains `next(neighbours)`;
   - for each neighbour batch: gathers the state columns (only if `k > 0`), calls the edge step (only if present), then appends one contribution per selected edge. A contribution is the target offset, the parent multiplicity (only if tracked) and the new slot values. It goes into slot `j`'s outbox bucket `p = targetOffset >>> partitionShift`, one bucket per target table and partition.
   - Outboxes are SoA primitive buffers. They grow geometrically under the governor and are reused across levels.
2. **Apply round.** Each job owns one or more target partitions `p` (an aligned power-of-two offset range, a multiple of 64 nodes). For each owned partition it:
   - clears the partition's next-parity bitmap words;
   - scans bucket `p` of every slot's outbox, in slot order;
   - for each contribution, checks the target in this order:
     1. If the target's `stamp` is already `epoch:L+1`, so an earlier contribution of this same level activated it, it combines: `Math.addExact` for multiplicity (overflow → D8 diagnostic), and min or max per slot. This holds for both activation policies, so every same-level contribution is combined. Under first-visit, the multiplicity is then the number of shortest walks.
     2. Otherwise, under first-visit, it drops the contribution when `visited == epoch`: an earlier level reached the target.
     3. Otherwise it activates the target: it initializes the target's multiplicity and state from the contribution, sets the stamp, the bitmap bit and (under first-visit) `visited = epoch`, and counts the entry.

     The stamp check comes first. Setting `visited` on activation therefore never rejects a later contribution of the same level, and only nodes reached at an earlier level are excluded, as `Activation policies` requires.
   - Only the partition's owner writes these words, so there are no atomics and no races.
   - The `partitionShift` is chosen per execution so that there are about `4 × workers` partitions per table, with a minimum span of 4096 nodes.
3. **Level end (coordinator).** Sums the per-job entry counts. If the total is at most the threshold and the run is still sparse-eligible (never in a dense run), it collects the sparse list; otherwise it switches to dense. It then reports the level.

A **sparse level** runs the same expand code inline, with one slot. Its apply step differs from the dense one only in where entries go:
- It writes each newly activated entry straight into the next sparse list, deduplicated by `stamp`, and never touches a bitmap word.
- Only one slot's buckets have contributions, so it applies just the buckets that are non-empty. It keeps a list of touched partitions in the slot rather than visiting every partition.
- At level end, if the next list exceeds the threshold, the coordinator switches to dense and builds the next bitmap from the list in `O(entries)`. From then on the run uses the dense path.
- A run that never went dense leaves the bitmap words untouched, so the next run's reset skips them (`Sparse levels cost what they contain`).

Activation, combination and deduplication are the same code for both paths, so the representation cannot change results.

**Outbox capacity** is per slot and per partition bucket. It grows geometrically from 64 entries when that slot's own contributions exceed it, and is never pre-sized from other slots' shares. Dynamic morsel assignment can therefore cause a few further geometric growths in later runs. Each is bounded by the slot's own peak, and none is a per-batch allocation. Pre-sizing every slot to the level's total would reserve about `workers ×` the contributions of a level, so it is rejected.

Results are deterministic (`Deterministic results under parallelism`): sums and min/max are order-independent, deduplication is by stamp, and the reported level's entry order is the ascending (table, offset) order of the bitmap. For the sparse list, the apply step emits entries in partition-then-insertion order and sorts the at most `threshold` entries by (table, offset) at level end.

**Alternatives rejected:**
- *Atomics per edge:* excluded by the hot-path rules.
- *Per-worker dense partial arrays:* cost `W × N` memory and an `O(W × N)` merge per level, even for small dense levels.
- *Pull-mode expansion:* it needs the opposite CSR direction, which a table may not store.

### D5. Edge-step hook and state columns

`graph` defines `EdgeStep`, with one method: `boolean refine(DataChunk neighbours)`. It returns false when nothing remains selected.

The neighbour chunk has:
- position 0: the target IDs;
- then the step's projected relationship columns, in step projection order;
- then `k` INT64 state columns (`stateColumn(slot)`), each holding the expanding entry's slot value for every child.

All columns share the chunk's state and selection. The runtime fills the state columns by gathering through `prefixOffsets()` from the parent entries. It does this only when `k > 0`, and once per batch.

The processor provides `PredicateEdgeStep implements EdgeStep`, created per worker slot over the slot's neighbour chunk:
- it wraps `ExpressionEvaluators.create(predicate, List.of(neighbours), governor, scope)` and returns `evaluator.select(neighbours)`;
- this is the build-time kernel path of change 105, the same path `Filter` uses;
- null predicate results deselect, as in `Filter`.

Change 134 and change 136 attach fused stages behind the same `EdgeStep` interface. The interface is the module boundary, which is why it is an interface: `graph` cannot reference `expression`.

**State update.** Each slot declares its `SlotSource`, either `CARRY` or `EDGE_COLUMN(position)`, and its `SlotCombine`, either `MIN` or `MAX`. The update is applied when contributions are appended: it either copies the gathered entry value or reads the INT64 relationship column at the child position. A null `EDGE_COLUMN` value skips the contribution.

These are closed enums and switches with no `default`. The loop variant is chosen once per neighbour batch, never per edge.

**Zero cost when unused:**
- with `edgeStep == null`, the batch loop has no call;
- with `k == 0`, no state buffer is reserved, no state column exists, and no gather runs;
- with multiplicity not tracked, there is no multiplicity buffer and no `addExact`.

The specialization is a branch per batch or per level. It is verified by counters (`EDGE_STEP_CALLS`, reserved state bytes) and by the allocation tests. No timing claim is made, so no JMH run is required by this change.

### D6. Public surface in `graph` (each type gets a support entry)

- `RecursiveGraph` (record): node-table extents (`tableId`, `maxOffset`) and `RelStep` records (`RelTableSource`, `RelDirection` or both, source and target node-table index, projected relationship column IDs).
- `RecursiveRun` (record): activation (`Activation.WALK` or `FIRST_VISIT`), `trackMultiplicity`, `List<StateSlot>` (at most 4: `SlotSource`, `SlotCombine`), `maxLevel`, `sparseThreshold` (default `FrontierRuntime.DEFAULT_SPARSE_THRESHOLD = 1000`).
- `FrontierRuntime`: the per-execution owner of all buffers (`AutoCloseable`). Its main method is `run(sources, LevelExecutor, IterationControl, LevelSink)`; it also has `close()`.
- `LevelExecutor` (interface): `int slots()`, plus `void run(int jobs, LevelJob job)` (blocking, bounded). Tests implement it inline; the processor implements it as `LevelRunner`.
- `LevelJob` (functional interface, implemented by the runtime): `void run(int slot)`.
- `IterationControl` (interface): `stopRequested()`.
- `EdgeStep` (interface): see D5.
- `LevelSink` (interface): `boolean level(int level, FrontierView view)`. It returns false to stop the run, which is how a consumer's limit ends iteration.
- `FrontierView`: a borrowed, coordinator-only view of the reported level, iterated in batches (`int fill(int from, ValueVector ids, long[] multiplicities)`) and with a `state(slot)` accessor. It is valid only during the `level` call.

Ownership metadata:
- `FrontierRuntime`: `EXECUTION_GLOBAL`;
- `RecursiveGraph` and `RecursiveRun`: `IMMUTABLE_PLAN`;
- `FrontierView`: `BATCH_LOCAL`;
- interfaces: `IMMUTABLE_PLAN`.

Every entry needs a row in `docs/not-for-humans/architecture-map.md` with its native counterpart (`src/include/function/gds/gds_frontier.h`, `frontier_morsel.h`, `gds_utils.h`). Support status is `implemented`, scoped to "runtime only; no Cypher surface until change 111". `RecursivePath` stays a placeholder.

In `processor`:
- `IterativeSink` (package-private interface, extends `PhysicalOperator`): `void iterate(LevelRunner runner)`;
- `LevelRunner` (package-private final class, implements `LevelExecutor`);
- `PredicateEdgeStep` (package-private).

Package-private types need no support entry.

### D7. Profile and JFR

New `QueryProfile.Metric` values, counted per operator:
- `RECURSIVE_SOURCE_RUNS`, `RECURSIVE_LEVELS`, `FRONTIER_ENTRIES`, `RECURSIVE_EDGES_SCANNED`;
- `EDGE_STEP_ROWS_IN`, `EDGE_STEP_ROWS_OUT`, `EDGE_STEP_CALLS`;
- `FRONTIER_DENSE_SWITCHES`, `LEVELS_INLINE`, `LEVELS_DISPATCHED`.

Per-level entry counts go through `MorselTracker`-style JFR events. Workers count into slot-local `long` fields, and the coordinator merges them after each round's join; the join is the happens-before edge.

### D8. Diagnostics

- Multiplicity overflow fails with a new stable diagnostic, `LBJ-graph-multiplicity-overflow`. It is raised as a `QueryExecutionException.failed` cause when it comes from a processor job.
- A misplaced iterative operator is an `IllegalStateException` at plan build. It is a programming error of the mapper, not user input.
- Driving from a scheduler thread is an `IllegalStateException` before submission.

## Native-plan check (proposal item)

Verified at `v0.22.1`. Native variable-length plans need no `ACCUMULATE` and no physical path-property probe when no path value is returned:
- `Planner::appendRecursiveExtend` (`src/planner/plan/append_extend.cpp:145-239`) always builds `HashJoin(probe = PathPropertyProbe → RecursiveExtend, build = source plan)`. It never inserts `ACCUMULATE`.
- `ProjectionPushDownOptimizer::visitPathPropertyProbe` (`src/optimizer/projection_push_down_optimizer.cpp:55-76`) sets `TRACK_NONE` and `writePath = false` when the path variable is unused. The mapper then maps the child directly (`src/processor/map/map_path_property_probe.cpp:46-48`), so no physical `PATH_PROPERTY_PROBE` exists for `RETURN b.x` or `RETURN count(*)`.
- `ACCUMULATE` appears in such a plan only through `HashJoinSIPOptimizer::tryProbeToBuildHJSIP` (`src/optimizer/acc_hash_join_optimizer.cpp:403-450`, append at `:448`). That happens only when build-to-probe SIP was rejected and the probe side qualifies (`:221-233`) and is the smaller side. It is a semi-mask optimization and does not change results. The usual recursive shape takes the build-to-probe path, which adds a `RECURSIVE_EXTEND_INPUT_NODE` semi-mask without `ACCUMULATE` (`:324-336`).
- `RemoveUnnecessaryJoinOptimizer` drops the source hash join when the build side is a bare property-less node scan (`src/optimizer/remove_unnecessary_join_optimizer.cpp:128-134`).

**Consequence:** change 148's later position does not block change 111. Change 111 must decide, in its own design, whether to reproduce the probe-to-build SIP case with the existing `FactorizedAccumulate` or to record that divergence; either way results are equal. This is reported to the maintainer as a finding of this change's plan, not as a blocker.

Recorded for change 111:
- TRAIL and ACYCLIC are enforced at output (`output_writer.cpp` `checkAppendSemantic`), not during BFS. This runtime's walk activation is therefore the right base.
- Node predicates of the recursive comprehension become a path-node semi-mask that is checked at output. Relationship predicates are evaluated per neighbour batch inside the scan, which is the `EdgeStep` position.

## Risks / Trade-offs

- [Two rounds per dense level add submit/join latency] → Levels are dense only above 1000 entries, and sparse levels never submit. `LEVELS_INLINE` and `LEVELS_DISPATCHED` make the cost visible for the change 137 and change 149 gates.
- [Outbox memory grows with the edges of one dense level] → It is leased and grows geometrically. Denial is a managed memory error. Change 138 spilling does not cover it, because a level is not a spillable blocking operator; a later change can bound it by splitting a level into sub-rounds.
- [Dense per-node arrays are sized by `maxOffset`, not by the reached set] → This matches native's dense state arrays. They are reserved once per execution and reported in memory status.
- [A coordinator-driven pipeline cannot become the root pipeline] → This is native's shape too (`FTableScan` above). The plan check makes the rule explicit, so a later change cannot violate it silently.
- [Subqueries (change 117) may run dependency pipelines from inside another pipeline's worker] → `isWorkerThread` makes that a deterministic failure instead of a deadlock. Change 117 must keep subquery coordinators off pool threads or extend this design.
- [Sparse levels run on the connection thread, outside `workerAllocatedBytes`] → The allocation tests measure the coordinator thread too (`AllocationBudget` measures the current thread).

## Open Questions

None that change the specs or the task breakdown. Change 111 decides how its operator maps `limitNum` and endpoints onto `LevelSink`.
