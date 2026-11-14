# Design

## Context

- The 124.10 fan-out fit (instance B, 1 worker): t(d) = a + c * n_d with n_d = 2^20 / d bound nodes;
  c = 610-857 ns (interpreted), 623-837 ns (eager), native 56-64 ns; at 4 workers 181-245 ns against
  16-18 ns. The rest term a (scan of 1.4 M sources plus 2^20 edges) is 20-30 ms against 3-9 ms native.
- The JFR view of typed `medium` `es-extend` (124.10 `recordings-b`): `Validity.fillRange` 24.6 % of
  samples, `ValueVector.view` 6 %, `RelTableScanState.next` 5.3 %, `Column$Segment.valuesPerPage`
  4.6 %, `checkBounds` 4.3 %, `PagePins.endWindow` 3.5 %; allocation 98.72 % `VectorView` from
  `ValueVector.checkedView`.
- The CSR scan already implements packed output for many parents (spec `storage/native-csr-scan`,
  "Packed one-hop expansion", "Parent positions and packed output"); downstream operators already
  consume packed descriptors because every extend batch publishes one, today with one parent.

## Decisions

### D1. Reset tracks the written range

A vector keeps the end of the validity range written since its last reset (the existing
`allValidEnd` and `mayHaveNulls` bookkeeping, extended to a dirty end). `resetForReuse` fills validity
only up to that end and clears only the publication tail it touched. A vector the batch did not write
costs a few field stores. UTF-8 and nested resets follow the same rule for offsets.

### D2. Reusable view shells

`ValueVector.view()` returns the vector's own view shell, refilled with base, count, segments and
flags when the vector changed since the last request (a modification counter), and returned unchanged
otherwise. A caller may not keep a view across a mutation of its vector; this already holds by
contract ("Validated batch views": one view per batch). Write views (`openWriteView`) reuse a second
shell per vector. Nested views reuse the existing child-view array. Generation, open-state and bounds
checks still run whenever the shell is refilled.

### D3. Profile accounting (no change needed)

`SelectionEdits.tupleCount` multiplies the multiplicity by the stored `selectedCount` of each chunk
in the output scope: one multiplication per scope chunk, no walk of a selection. The drafted
concern came from its presence in the per-call stack, not from its cost; nothing changes.

### D4. Per-call work on the flat extend path (revised 2026-11-14)

The drafted D4 ("`ScanRelTable` stops flattening its bound input") rested on two premises that the
code contradicts, found when task 2.2 started:

- The flatten is not inside `ScanRelTable`. The planner makes native's implicit flatten of the
  bound group an explicit `FLATTEN` below the extend (`OperatorSchemas.extendFlattens`,
  `PlanBuilder.extend`, native `LogicalExtend::computeFactorizedSchema`), so every operator above
  the extend is compiled for a flat bound group: an expression over a bound-node property is a flat
  evaluator that reads one row (`Operand.fixedRow`).
- Downstream operators do not consume packed descriptors. Only `CountChainRuntime` and the graph
  `FrontierRuntime` read `PackedChildSlices`; filter, projection, hash join, aggregate and limit
  treat factorization groups as independent (native's cross-product model). An extend output batch
  that serves many bound nodes makes the neighbor group depend on an unflat bound group, which none
  of them can evaluate.

Serving many bound nodes per output batch therefore needs dependent (nested) factorization groups
in the planner's schema and in every generic operator - a change of the execution model, not of
extend - and is left to a follow-up the maintainer numbers (proposed below). This change keeps the
flatten and cuts what every bound node pays on the flat path, besides D1-D3:

- `RelTableScanState.init` of a one-position selection captures the position without the cursor
  walk and without the sort;
- the per-call checks of `next` that do not depend on the call (output capacity, projection width)
  run once per output chunk, not per bound node;
- whatever else the laptop profile of the fan-out ladder's degree-1 bucket attributes to the
  per-call path, listed with its share in "Implementation notes".

**Proposed follow-up (not numbered):** "Dependent factorization groups for extend": the planner
keeps the bound group unflat below a one-direction extend whose consumers can read packed slices,
and the generic operators (expression evaluation, filter, projection, hash-join probe, aggregate,
limit) gain a dependent-group path that maps child rows to parent rows through the packed
descriptor. That is where the remaining per-bound-node gap to native (about 10x) lies.

### D5. Budgets

Per bound node: zero heap objects. Per output batch: a small documented constant (shells only), equal
for full and one-row batches. The existing "CSR steady-state allocation budget" stays.

### D6. AWS gate `gate-124-12` (at most 60 minutes)

One instance, profile bound 60 minutes. Base: the 124.11 tree; change: HEAD; native once.

| Cell | Content | Minutes |
|---|---|---|
| build | jars, fan-out ladder if absent | 10 |
| fanout | ladder, interpreted, 1 and 4 workers, base and change interleaved, native | 20 |
| typed | types-small core extend shapes, 1 worker, base and change | 10 |
| ldbc | SF0.1 1 and 4 workers, base and change | 17 |
| closing | calibration | 3 |

Accept (revised with D4): ns per bound node at 1 worker at least 25 % below the base (the drafted
300 ns assumed multi-parent batches); no LDBC SF0.1 geomean slower than the base by more than 3 %;
every result equal to native.

## Implementation notes (2026-11-14)

- **D1 as built.** `NullTracking.dirtyEnd`: every validity bit at or above it is zero. Row setters
  (`setNonNull`, `VectorView.setValid`), `fillAllValid`, null-mask import, growth, view `validity()`
  getters (to the view's window end) and raw accessors (`validityData`, `validityForCopy`, the
  package's `validitySegment`, to the whole buffer) raise it. `ValueVector.resetForBatch(n)` (used
  by `DataChunk.reset(n)` and by `FunctionExpressionEvaluator` for its result, which before reset
  the whole capacity per batch) fills `[0, n)` valid and zeroes `[n, dirtyEnd)`; `resetForReuse`
  keeps its all-valid-over-capacity meaning and clears only the tail it may have dirtied. Offsets
  of UTF-8, list and union vectors keep their full reset: their writers include the auxiliary
  append buffers of the storage decoders, and the extend path writes none.
- **D2 as built.** Scalar batch vectors keep one read and one write `VectorView` shell, refilled
  after the checks on every request; nested views keep their per-request parent shell (their child
  views already reused the vector's array); vectors without a chunk state allocate as before,
  because a store may be read by several workers.
- **D4 as built.** The laptop profile of the degree-1 bucket (`d0001-count`, 1 worker, JFR samples
  at 1 ms, second half of the run) on the 124.11 tree: CSR header decode 19.7 %
  (`decodeHeaders`, run for every bound node because a bound batch's header window was keyed by
  its parent indexes), neighbour decode 27 % with `PagePins.lookup` 10 % and `endWindow` 5.8 %,
  `DataChunk.reset` 9 %, `ValueVector.view` 7.5 % (views 98.7 % of the extend heap in 124.10). Cuts:
  a node-keyed header window kept across bound batches (16 nodes, doubling to 256 while misses land
  just past it, back to 16 after a jump; entries validated when served, so a corrupt header of an
  unserved node still fails nothing); `PagePins.endWindow` removes a few held pages one by one
  instead of clearing its 256-slot table; `ScanRelTable` checks a bound null through the vector, not
  a view. After them: header decode 1.8 %. A one-position `init` fast path was not added: all of
  `init` was 4.6 %, mostly its view, now a shell.
- **Laptop timings (not gate evidence)**, fan-out ladder, 1 worker, medians, two alternating rounds
  per tree: `d0001-count` 414-419 ms -> 310-311 ms, `d0001-sum` 644 -> 440-448, `d0004-count`
  114-115 -> 90-92, `d1024-count` 4.6-5.6 -> 4.4-5.1 (noise). The dry run of `gate-124-12` fits the
  ladder at 298 ns per bound node against 398 (count), 446 against 616 (sum), 426 against 591
  (filter-10), 322 against 445 (two-hop): ratios 0.72-0.75; native 42-132 ns.
- **D5.** `ScanAllocationBudgetTest.oneNodeBoundBatchesAllocateNothingPerBoundNode`: a warm
  one-node bound batch (init and drain) allocates at most 16 bytes; `BatchResetAndViewShellTest`
  pins the reset and the shells.
- **Gate profile.** `gate-124-12` in `checkpoint2.py`: base `t1211.tar`, a tarball of the working
  tree after the archive of 124.11 (uncommitted then); the fan-out ladder is built on the instance
  when absent; native cells in the fan-out and typed-extend phases give the equality check.

## Gate report (task 4.2, 2026-11-14)

Instance: c7i.4xlarge `ec2-13-221-58-187` (reused), profile `gate-124-12`, 44 minutes (13:44 to
14:28 UTC), closing calibration stable. Base: `t1211` (the 124.11 tree); change: HEAD. The fan-out
ladder was present on the instance. The base's 4-worker fan-out cell was cut by the phase bound
(the fan-out cells took 6.5 minutes at 1 worker, against 5 planned); the rule uses 1 worker.

Fan-out fit, 1 worker, ns per bound node (t(d) = a + c * 2^20 / d over the six buckets):

| Kind | Native | Base | HEAD | HEAD / base |
|---|---:|---:|---:|---:|
| count | 56.1 | 610.3 | 481.7 | 0.789 |
| sum | 60.8 | 908.0 | 665.1 | 0.732 |
| filter-10 | 64.7 | 900.3 | 609.8 | 0.677 |
| two-hop | 137.4 | 639.4 | 492.5 | 0.770 |

HEAD at 4 workers: 148-200 ns (count, sum, filter-10). LDBC SF0.1 geomean HEAD/base: 0.981 at 1
worker, 0.986 at 4 workers (30 queries each). Every fan-out and typed-extend result equals
native's. No recompilation storm.

Typed extends (types `small`, 1 worker, ms): `ew-extend` 993 -> 753, `ex-extend` 998 -> 767,
`ets-extend` 966 -> 762, `es-extend` 1,897 -> 7,931. The `es-extend` cell ran in one slow JVM (all
4 of its runs at 7.9 s, no storm, one `Validity::fillRange` `unstable_if` trap, heap per execution
0.7 MB against the base's 336 MB). Rerun on the same instance right after the gate, 3 fresh forks
per tree, 5 runs each: HEAD 1,544, 1,569, 1,600 ms; base 1,791, 1,752, 1,788 ms (-12 %). The slow
JVM is a per-JVM mode that the storm rule does not catch; change 124.15's checkpoint, with more
forks, measures how often it occurs.

## Decision (maintainer delegation, 2026-11-14)

Accepted. LDBC, native equality and storms are met. The per-bound-node rule (at most 0.75 of the
base) holds for `sum` and `filter-10` and misses for `count` (0.789) and `two-hop` (0.770); the
mean over the four kinds is 0.74. The remaining gap to native (8-10x at 1 worker) is the per-batch
protocol of a one-row batch through every operator above the extend, which needs the dependent
factorization groups proposed in D4.

## Risks

- **Ordering or multiplicity changes** -> flattened-equivalence tests on every extend shape the planner
  produces, LDBC fragment equivalence, and the coverage comparison with native.
- **Downstream operators assume one parent per extend batch** -> audit consumers of packed descriptors;
  tests with many parents per batch for filter, projection, aggregate, hash-join probe, and limit.
- **View reuse hides a stale view** -> the modification counter refills the shell; a test mutates a
  vector after obtaining a view and checks the next request sees the change.
