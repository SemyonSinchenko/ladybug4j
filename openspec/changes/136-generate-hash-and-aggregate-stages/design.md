# Design

## Context

See proposal.md for the motivation and the maintainer's coverage decision (change 135.10, 2026-11-19;
change 135.25 D7).

State of the code this design starts from (HEAD `ade69032`, change 161 committed):

- **Code generation reaches only expression regions.** `PhysicalMapper.expressionStages` cuts runs
  of adjacent filters and projections; sinks, extends, flattens and limits end a region. The one
  generated kernel inside another operator is the extend predicate kernel of change 135.16
  (`ScanPredicateStage`, bound through `StageBindings.predicateKernels`); it is compiled at prepare in
  every non-interpreted mode and is not tiered in the background.
- **Module direction:** `codegen` depends on `processor`. Processor owns the seams (`RegionStage`,
  `ScanPredicateStage`, `StageBindings`); codegen implements them.
- **Generated classes** are ClassFile bytecode (change 151.1) implementing
  `CompiledStage.run(StageFrame)`; the constant-pool allowlist admits `java.lang.*`,
  `java.lang.foreign.*`, `codegen.runtime.*`, the stage ABI, `ErrorSink`, `FunctionValueException`
  and `function.kernel.*Definitions`. No processor or storage type.
- **None of the hash, aggregate, join or top-k operators uses generated code.** Their per-batch calls
  are concrete methods (`AggregateFunction.updateEach/updateAll`,
  `HashTable.WorkerPartitions.findOrAppend/append/locateAll`, `OrderKeys.encode`).
- **What is per-type in those operators** (pinned in `PerTypeDispatchSitesTest`):
  - key hashing: `AggregateWorker.hashKeys`, `HashJoinBuild.hashKeys`, `VectorHashFunctions.hash`
    (one switch per key per batch), calling `HashDefinitions`;
  - probe key words: `HashTable.loadProbeWords`/`wordsOf` (change 135.3), used when no key view has
    nulls; the word compare `wordsEqual` itself is type-free;
  - the stored-key compare (`storedKeyEquals`, `probeKeyEquals`, `keysEqual`), one switch per
    candidate, allowed by "Per-type dispatch sites are pinned";
  - aggregate updates: `AggregateFunction.updateByArea`/`sumEachInArea`/`offerEachInArea` (one
    switch per aggregate per batch, one loop per aggregate per area), the one-entry paths
    (`updateAll`, `sumAll`, `offerAll`, `offerBatchExtreme`);
  - top-k: `OrderKeys.encode` (one switch per key per batch) and the leading-key pre-filter
    `FixedWidthValues.keepOrderKeysAtMost`.
- **What is type-free:** the directory walk, tags, word compare, append, partition sort, chunk growth,
  finalize (direct / chained / runs), the radix sort and compaction of top-k runs and
  `OrderKeys.compare`/`compareUnstored` (a `mismatch` over encoded bytes), the result-source merge
  loop.
- **Top-k has no heap.** It keeps a run, sorts and compacts it to `k` rows when it passes
  `max(10 240, 2k)` rows, and filters later rows against the boundary record.
- **Hash-join keys are node internal IDs only** (id-hash-join "Supported hash join shape").
- **Aggregate arguments are materialized** by the projection the planner places before the
  aggregate (`Planner.planProjectionBody`); `AggregateSpec` holds only a `DataPos`.
- **The sum and count steps have no kernel definitions:** the checked 128-bit accumulation with
  multiplicity (`addSumAt`, `Math.multiplyHigh`) and the count overflow are inline in
  `AggregateFunction`. `MIN`/`MAX` already call `ComparisonDefinitions`.

## Goals / Non-Goals

**Goals:**
- One generated stage per hash, aggregate, distinct, join and top-k operator, specialized to its
  schema, that removes the per-key and per-aggregate dispatch and the one-loop-per-aggregate passes.
- Aggregate arguments fused into the update loop.
- The same worker state on both paths, so a worker switches at any morsel boundary and the spill
  changes 137-140 see one layout.
- Every operation keeps one definition; table mechanics keep one implementation.

**Non-Goals:**
- Generated code for the type-free mechanics listed above (D2).
- The result-source merge (`HashAggregateScan.mergePartition`, `AggregateMerge.applyDistinct`), D2.
- Expression fusion into the build, probe and top-k (proposal, Non-goals).
- Nested (`LIST`, `STRUCT`, `MAP`, `UNION`) key schemas and nested aggregate payloads: they run
  interpreted with a recorded reason. No implemented aggregate function takes a nested argument.
- The full sort (no limit or an overflowing window): its per-row work is the same encoding but it is
  not a top-k; it stays interpreted. Recorded as a candidate if the gate shows the encode in its
  profiles.
- A Vector API kernel inside these stages. The ID-hash vector path of `VectorHashFunctions` stays on
  the interpreted path under its existing policy.

## Decisions

### D1. Operator stages are borrowed kernels behind visible operators, in phases

An operator stage is not a region that replaces operators. The operator stays, owns its worker state,
and calls the stage per batch, the way `ScanPredicateFilter` calls the extend predicate kernel.
Because the stage may not reference a processor type, the operator calls the table between stage
phases:

| operator | stage phase 1 | shared, by the operator | stage phase 2 |
|---|---|---|---|
| hash aggregate / distinct | [fused region runs]; group hash and probe key words into frame arrays | `findOrAppend`, `locateAll` | all aggregates' updates per state area, fused arguments; then the hashes of each `DISTINCT` aggregate's table, followed by that table's `findOrAppend` |
| simple aggregate | [fused region runs] | one entry | one-entry updates of all aggregates |
| hash-join build | hashes of the build keys | `append` with multiplicity copies | - |
| hash-join probe | hashes of the probe keys | `first`/`next`/`directEntry`, `VectorKeyEquality` on IDs, payload gather | - |
| top-k sink | leading-key pre-filter, then encode of all keys of the kept rows into the run | record filter, `reduce` | - |

- **Processor seam:** `OperatorStage` with a per-worker `Factory`, bound per operator id through an
  `OperatorStageBinding` in `StageBindings.operatorStages`, next to `predicateKernels`. The phase
  interfaces extend it: `KeyHashStage` serves the aggregate, distinct, build and unflat-key probe
  hashing, which all hash (key views, flat rows, tuple rows) into a hash vector the same way; the
  aggregate update and top-k phases get their interfaces with their implementations. An aggregate
  sink binds an `AggregateStage` that holds its group-key hash stage and one argument hash stage
  per `DISTINCT` aggregate; each is a small class of its own in the stage cache, so equal key
  schemas share a class across operators. The operators stay package-private: the public record
  `KeyHashSchema` reads an operator's key schema at prepare. A worker-side `OperatorStageTap`
  adopts a published stage at a morsel boundary and times interpreted batches. These are real boundaries: two implementations (none and
  generated), an ownership boundary (processor/codegen), and the test seam for the differential
  tests. The interpreted path stays the operator's own code, not a third implementation behind the
  interface: a null stage means interpreted, as for `ScanPredicateFilter`.
- **Generated ABI:** `CompiledOperatorStage` in `codegen` with `boolean phase1(OperatorFrame)` and
  `boolean phase2(OperatorFrame)`. `OperatorFrame` (in `codegen.runtime`) extends the `StageFrame`
  idea with public primitive arrays: hashes, key words, entry handles grouped by area (the
  `AggregateEntries.byArea` view), per-area segment and column bases, multiplicity, top-k run segment
  and write cursor. The codegen adapter fills it from the operator's worker state once per batch
  (validate once per batch, then raw loops).
- **Alternative rejected:** emitting the directory walk, append and growth into the stage. It would be
  a second implementation of the table (AGENTS "one definition"), it needs processor types in the
  constant pool, and its type-free part gains nothing from specialization (change 135.13 D1: what
  remains is word loads and compares already free of dispatch).
- **Alternative rejected:** a region that ends with the sink and replaces it. Sinks own durable
  worker state that later pipelines read (finalize, scan, merge); replacing the operator would move
  that ownership into codegen.

### D2. What is generated and what stays shared

Generated: every place listed in Context under "what is per-type", except the per-candidate stored
compare (allowed per candidate, and only reached for null-bearing or non-word keys) and the nested
key paths. Shared: everything under "type-free".

The result-source merge is not generated in this change. It touches each worker's entries once
(groups × workers, not input rows), and change 135.10/135.13 profiles never placed it in a top frame.
The gate (D10) reports its share; a share above 10 % of a gate query becomes a proposed follow-up.
This narrows the proposal's "every operation" by that one loop, and the maintainer confirms it at
review.

### D3. Aggregate state steps as definitions

New `function.kernel.AggregateDefinitions`, checked definition shape, extracted bodies covered by the
body fingerprint (row-operation bodies have no version lines):
- `addCount(count, amount)` and `multiplyCount(valid, multiplicity)`;
- one signed and one unsigned integer sum step over the value widened to 64 bits by the caller (as
  `HashDefinitions.hashInteger` takes it), word-split for the 128-bit state
  (`sumSignedLow/High(sumLow, sumHigh, value, multiplicity)`), so one step serves every width;
- `sumDouble(sum, value)`, a `FLOAT` widened by the caller, called once per unit of multiplicity as
  today (class Javadoc of `AggregateFunction`, so bit patterns stay);
- `INT128`/`UINT128` sum steps row by row in native's overflow order (change 123);
- for every step an overflow test (`addCountOverflows`, `sumSignedOverflows`, ...), evaluated by the
  caller before the step, which raises on its failure path with today's messages.

Why overflow tests rather than an error sink: the first AWS A/B of task 1.4 (host C, 2026-12-03,
`GroupedAggregateBenchmark`, HEAD tree against the change, alternated twice) measured the sink form
at 1.375x HEAD for one-area `INT64` `SUM` (its `takeFailure` stores a heap field per row), and
1.10-1.15x with a read-only sink check. The overflow-test form restores the loops' former shape: one
predictable branch per value and no sink state.

**Task 1.4 measurements** (AWS host C, `c7i.4xlarge`, C1E/C6 off, CPU 2, HEAD tree against the
change tree alternated base/head twice, `benchmark/harness/remote/gate136-steps.sh`; logs in the
agents' scratch):

| run | form | `SUM` (`updateBatch`) | `COUNT_STAR` (`updateBatch`) | `MIN`/`MAX`, `groupOnly` (untouched) |
|---|---|---|---|---|
| 1, smoke | error sink, `takeFailure` per row | 1.10-1.38 | 1.02-1.26 | 0.83-1.30 (fork noise) |
| 2, smoke | error sink, read-only check | 1.11-1.15 | 0.83-1.12 | 0.88-1.16 |
| 3, smoke | overflow-test definitions | 0.83-1.04 | 1.06-1.41 (base spread 1.4) | 0.86-1.05 |
| 4, grid (2 forks), `COUNT_STAR` only | overflow-test definitions | - | 0.98 / 1.13 / 1.15 / 1.03 | `groupOnly` 0.995-1.035 |

`SUM` is at parity in the overflow-test form. `COUNT_STAR`'s `INT64` and `INT32` cases run identical
code (the argument is never read) yet differ by up to 13 % within one run, so its geometric mean of
1.07 lies inside the measured noise; the change gate (D10) re-measures the aggregate queries end to
end.

The interpreted loops (`sum*sInArea`, `sumAll`, `countStarsInArea`, `countValidInArea`,
`CountInputs`) call them; no other method adds into a sum state. Semantics do not change, so no
kernel version moves beyond the new lines; `KernelDescriptorsTest` pins the new fingerprint. The
interpreted JMH cases (`GroupedAggregateBenchmark`, `OneEntryMinMaxBenchmark`) run before and after
the extraction; a slowdown beyond 5 % is fixed before the generated work continues (C2 should inline
the calls; `HotLoopJitTest`'s watched loops must still reach C2).

### D4. Aggregate update phase

- One loop per state area over the batch's entries in `byArea` order, all aggregates of the operator
  in the loop body, so per row: each argument's value and validity loads, the definition calls, the
  stores. Every entry sees its rows in row order (hash-aggregate "Grouped updates per state area").
- Flavours per batch from exact facts only: one-entry batch (the simple aggregate and the identity
  grouping), each argument's may-have-nulls, flat or unflat argument, selection form. The branch-free
  `MIN`/`MAX` reduction of change 135.14 is the one-entry no-null flavour, calling the same
  definitions. At most two flavours per call site (kernel-emitter "Loop flavours from exact batch
  facts").
- Declined forms keep the interpreted update for the whole batch (the stage returns `false`):
  `MIN`/`MAX` over `STRING` (its out-of-line string store), `BOOL` (bit-packed values) and
  `INTERVAL` (normalized comparison and canonical spelling). The report shows the sink's stage as
  generated whenever any of its parts is; the profile counts the batches each path ran.
- State addressing: a state column starts at `base + capacity * offset`, which need not be a
  multiple of the value width, so the generated loops load and store through
  `codegen.runtime.StateOps` at byte offsets. The `DOUBLE` and `FLOAT` `MIN`/`MAX` state is stored
  through `doubleToLongBits`/`floatToIntBits` (canonical NaN), as the interpreted loops store it.
- Method size: the aggregates are emitted in groups, one method per group and area; the compiler
  halves the group size until every method fits 8,000 bytes (a 61-aggregate schema splits into
  groups of 8).
- **Overflow order:** the interpreted updates run aggregate by aggregate, each over every area, sums
  before counts within an area. The generated loops record each aggregate's first failure in the
  frame and go on; the adapter then raises the lowest aggregate's, so the batch fails with the
  interpreted error (`AggregateUpdateStageTest.aLowerAggregateOutranksAnEarlierArea`).
- **One-entry flavour (task 4.2):** an argument that is a factorized group outside the key group,
  and every argument of the simple aggregate, is reduced over its selected rows for each tuple, as
  `updateAll` does: integer sums as an exact 128-bit total (the sum step with multiplicity 1) and one
  step times the multiplicity; 128-bit sums row by row; floating sums in row order once per unit of
  multiplicity; `MIN`/`MAX` as the batch extreme under the comparison definition's total order;
  `COUNT` as valid rows times the multiplicity, whose own overflow ("rows times multiplicity") is a
  third failure kind. The flavour is chosen per aggregate and batch from the exact chunk layout.

### D5. Fused arguments

**Maintainer decision (2026-12-04):** fuse in this change, as `hash -> sum(+arg)`: the argument nodes
are evaluated inside the update phase's loop, where each value is consumed at once, so no argument
column or scratch buffer exists. Not `hash(+arg) -> sum`, which would only move the buffer into stage
scratch. The batch phases stay (hash, shared locate, update): a row-at-a-time hash-probe-update loop
loses on tables beyond the caches (change 104 K2). This needs the expression node renderer of
`StageBytecodeEmitter` refactored to run over a row source other than the region's ascending mask
loop: the update loop's positions, in state-area order. The existing region tests are the safety net.

- **Which region and which arguments:** the expression region whose last operator directly precedes
  the hash or simple aggregate sink of the same pipeline. An aggregate's argument is fused when
  (a) the aggregate is not `DISTINCT`, its update has a generated form, and its argument chunk is
  the sink's only unflat input chunk, so the update visits every selected row of that chunk exactly
  once, as the projection does (`KeyHashSchema.fusable`); (b) the region writes the argument
  position with an unflat node that is no group key and no other argument's position unless that
  aggregate is fused too; (c) no selection refinement of the region follows the write, so the
  projection saw exactly the rows the sink sees; and (d) the argument's own nodes - the unflat call
  and `CASE` nodes it reads transitively, stopping at leaves, flat nodes and nodes another
  projection writes - are read by nothing but each other and the fused writes. An argument failing
  a test stays materialized; the rest of the unit is unchanged.
- **One class, one unit:** the region's class gains the update (`CompiledOperatorStage.update`),
  keyed by the region's canonical text plus the update's canonical text and the fused roots; the
  region's partition leaves the fused nodes out of its runs and its fused writes unwritten (the
  output vectors are installed but keep an empty window). The update renders each fused argument's
  nodes with the region's node renderer over the update loop's row (`positions[a][i]`, in state-area
  order), reading the region's `StageFrame` (`OperatorFrame.expression`): its input columns, flat
  batch values, written outputs, UTF-8 copies and error slots, and the instance's constants. The key
  and `DISTINCT` hash parts stay their own small classes.
- **Binding and the switch:** per worker, the region's state (generated, or adaptive) hands a
  `FusedUpdate` link to the sink through `WorkerContext`; the link is active exactly while the
  region's state runs generated. The sink checks it per batch: active, it updates through the
  region's instance and frame (the argument columns were not written); inactive, it uses its own
  update part or the interpreted update over the written columns. So the region and the update
  switch together per batch, whatever the timing of an adaptive publication. In eager and tiered
  mode the aggregate keeps no update part of its own; in adaptive mode it keeps one for the batches
  its region still runs interpreted, and the fused update follows the region's own trigger.
- **Errors:** the region's runs use the deferred first-error protocol; a fused argument node records
  its failure with its row in the region's frame, keeping the lowest row per node since the update
  visits rows in area order (`StageFrame.recordFailure` keeps the lower row). After the update the
  lowest failing node is raised as the region raises it, under the projection operator, before any
  overflow of the same batch, because on the interpreted path the projection raises before the
  update runs. A failed batch publishes no state the query keeps (the query fails).
- **Fallback:** a region that falls back - an `UNSUPPORTED` fused node, any other analysis failure,
  or a failed compilation in eager and tiered mode - makes the whole unit interpreted, with the
  region's reason on the aggregate's report line too. Verification mode does not fuse (group 7.1).

### D6. Tiering, binding and the switch

- Eager, tiered and verification follow `StatementStages.compileLocked` with the regions.
- Adaptive: the measured time is the operator's own per-batch work, one clock pair per batch around
  the sink's `consume` (for the probe, around its work minus its input pull, as `HandOffTap` does).
  It accumulates in worker-local primitives and flushes per morsel or 1,024 batches into the stage's
  shared total, under the 200 ms budget of change 151.2.
- A worker reads the published binding at each morsel boundary (`worker.morselCount()` change) and
  adopts it; the worker state is the same, so adoption is a pointer swap plus the frame fill. A
  single-morsel sink (the coordinator's one-worker dependency pipelines) adopts on the next execution.
- The extend predicate kernel keeps its compile-at-prepare rule; this change does not touch it.

### D7. Verification

- Sinks: in verification mode the operator keeps a second, interpreted worker state; every batch is
  consumed by both; finalize compares the two states' results per key (aggregate, distinct: key →
  values by bit pattern; build: per partition, the multiset of (hash, key, payload); top-k: the run
  records in order). A mismatch raises `CodegenVerificationException` naming the operator. Memory
  doubles in this mode only.
- Probe: per batch, both paths into separate outputs, compared on selection, payloads, marks and
  counts, as `VerifyingRegionStage` does for regions.
- `Fault.WRONG_RESULT` perturbs one aggregate step / one hash / one encoded byte so the test can show
  verification fails.

### D8. Cache key, report, profile

- An operator stage has its own canonical IR (`OperatorStageIR`): kind and key types, and with the
  later phases aggregate functions with argument types and `DISTINCT` flags, sort directions and null
  placement, the `k` bound class (prefilterable or not), and the fused region's canonical text.
  Nullability, flatness and the selection form are per-batch facts the loops read, so they are not
  part of it. Values of parameters and literals stay out, as for regions. Operator classes are
  emitted by `OperatorStageEmitter`, part of the stage emitter, under its own version in the key
  (`operatorEmitter=`), so region keys do not move.
- Report: `AGGREGATE #id`, `DISTINCT #id`, `BUILD #id`, `PROBE #id`, `TOPK #id` lines with status,
  cache, class size, compile time, fused argument nodes and fallback reason. New
  `FallbackReason.UNSUPPORTED_SCHEMA`.
- Profile: `GENERATED_ROWS`, `GENERATED_BATCHES`, `INTERPRETED_BATCHES`, `INTERPRETED_REGION_NANOS`,
  `SWITCHED_WORKERS` recorded under the operator id; the operator's own counters (entries, resets,
  boundary-rejected rows) unchanged.
- `support-matrix.json`: new `CodegenContracts` entries for the operator stages; architecture-map rows.

### D9. Budgets and method shape

- Each phase and each area loop is its own method; a stage with many aggregates splits the update
  loop into groups of aggregates per method when one method would pass 8,000 bytes, keeping row order
  per entry (all groups run over the same `byArea` order). If a split method still passes the budget,
  the stage falls back with `BYTECODE_BUDGET`.
- Generated classes are excluded from `HotMethodSizeArchitectureTest`; the processor seams and
  codegen adapters added by this change are added to its hot class list.
- Allocation: the frame and its arrays are sized at worker setup from the vector capacity and grown
  only with the operator's own growth; allocation-budget tests per operator run generated.

### D10. Gate

AWS, the change 135.10 kit (`rebaseline.py`) and a `gate136.sh` in `benchmark/harness/remote/`, three
hosts, C1E/C6 disabled, one session, pinned jar, one worker on one CPU plus the four-worker LDBC
cells:

| host | cells | modes |
|---|---|---|
| A | LDBC SF0.1 and SF1, 30 queries, 1 and 4 workers | interpreted, eager, adaptive |
| B | typed `medium` and `large`, the group/agg/distinct/topk queries | interpreted, eager, adaptive, native |
| C | change 103 class A, change 47 aggregate queries; JMH per operator family | interpreted, eager, adaptive |

Report per operation family and scale: eager/interpreted, adaptive/interpreted, each to native, and
the per-row slope `b` of `t_ladybug4j = a + b * t_native` (change 135). Checksums must match in every
cell.

Rules:
- **Adaptive regression:** adaptive/interpreted must not exceed the 5 % noise rule on any workload
  geometric mean (change 151.2's rule). If it does, the change stops before archive.
- **Losing family:** a family whose eager steady state on typed `large` is slower than interpreted
  beyond noise is reported with its profile. The maintainer's coverage decision and the AGENTS rule
  that a losing mechanism is narrowed or removed then conflict for that family, so the change stops
  and escalates with a recommendation instead of choosing. The hash-join probe is the expected case:
  change 104's K2 found a generated hash probe in main memory slower.
- LDBC SF10 is not built here (proposal).

## Risks / Trade-offs

- [The phased ABI keeps a call boundary between phases] → the boundary is per batch, not per row;
  the profile of D10 shows whether the table phase dominates.
- [Little to specialize in the join build and probe: IDs only, hashing and a type-free walk] → covered
  by the maintainer's decision; D10's losing-family rule handles a loss.
- [C2 cost of 50-140 ms per class] → operator stages compile only under the measured-time trigger in
  adaptive mode; an aggregate and its fused region are one class.
- [Extracting the sum and count steps slows the interpreted loops] → D3's JMH before/after and
  `HotLoopJitTest` before the generated work builds on them.
- [Verification doubles sink memory] → verification is a test mode, never a default.
- [Spill changes 137-140 rely on one state layout] → D1 keeps the operator's state as the only state;
  the stages hold none.
- [The merge and the full sort stay interpreted] → recorded in D2 and Non-Goals with the follow-up
  threshold.
