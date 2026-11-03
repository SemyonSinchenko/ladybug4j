# Design

## Context

See proposal.md for the defect and the native reference. The relevant current code:

- `processor/.../processor/SelectionEdits.java` holds the package-private class
  `SelectionEdits.Saved`. It is a reusable copy of one chunk's selection (form, domain, positions,
  bitmask words) with `save(chunk)`, `restore(chunk)`, `selected()` and `position(i)`. Its buffers
  are `HeapScratch` arrays that grow to at most the chunk capacity. `Flatten`, `Skip` and
  `HashJoinProbe` use it to port native `saveSelVector` and `restoreSelVector`.
- `Filter.next()` pulls the input, then calls `evaluator.select(selectChunk)`. That goes to
  `Selections.select` (expression module), which publishes the refined selection through the
  chunk's `SelectionWriter`. Nothing restores it before the next `input.getNextTuple()`.
- `NodeLabelFilter.next()` refines an unflat ID chunk's selection through its `SelectionWriter`
  in the same way, with no restore.
- `codegen/.../codegen/GeneratedRegionState.next()` pulls the input, evaluates the stage, and on
  success calls `publish()`, which writes each refined domain's selection. It already restores the
  result-set multiplicity it changed (`savedMultiplicity`) before the next pull, but not the
  selections.
- `codegen` depends on `processor` (`codegen/build.gradle.kts`), not the other way round.

Native (`ladybug/src/processor/operator/filtering_operator.cpp`): `saveSelVector` keeps the
child's selection pointer once, copies the current selection into a private vector (a memcpy of
the selected positions, or an unfiltered flag), and installs the copy. `restoreSelVector`
reinstalls the child's pointer. Native thus pays one O(selected) copy per pulled tuple, and so does
this design.

## Goals / Non-Goals

**Goals:**
- Every path that refines a group's selection in place undoes the refinement before the next pull:
  `Filter`, `NodeLabelFilter` and `GeneratedRegionState`.
- One saved-selection implementation, shared by all six users.
- No per-batch allocation, and no extra work for an `ALL` selection beyond O(1).

**Non-Goals:**
- Matching native's plan shape (a hash join on `m._ID`).
- `Selections.select` and the generated stage's internal working masks stay as they are. The fix
  is at the operator boundary, as in native.

## Decisions

### D1. One public saved-selection class in `processor`

Move `SelectionEdits.Saved` to a top-level `public final class SavedSelection` in the
`processor` package. Keep its behaviour, and make the methods that `codegen` needs public:
`save`, `restore`, `selected`, `position`. Update `Flatten`, `Skip` and `HashJoinProbe` to use it.
Its lifetime is `WORKER_LOCAL`. Give it one `ProcessorContracts` support entry (with the
diagnostic ID and status pattern of the existing processor entries), one
`docs/not-for-humans/architecture-map.md` row, and one `OwnershipMetadataTest` classification.
Change 118 found that the architecture tests require these for every new public class.

*Alternatives:*
- (a) A copy inside `codegen`. Rejected: that would be a second implementation of the same
  operation.
- (b) Move it to `common/vector`. Rejected: no other module needs it, and `processor` is where
  native's `SelVectorOverWriter` lives.

### D2. An `ALL` selection saves in O(1)

`save` of an `ALL` selection records `start` and `count` and does not fill `positions`. `position(i)`
returns `start + i` for `ALL`. `restore` already reinstalls `ALL` from `start == 0` with
`selectAll`, which is O(1). Filters mostly see `ALL` batches straight from scans, so the common case
gains no copy loop. `INDEXED` and `BITMASK` copy O(selected) and O(words), as native's memcpy does.
`Flatten`'s and `HashJoinProbe`'s reads through `position(i)` are unchanged in meaning.

### D3. Operator protocol (the `Skip` pattern)

`Filter` gets a worker-local `SavedSelection saved` and a `boolean edited`. Both exist only when
the evaluator's result is unflat; a flat predicate refines nothing. `next()` becomes:

```
loop:
  if (edited) { saved.restore(selectChunk); edited = false; }
  if (!input.getNextTuple()) return false;
  if (saved != null) { saved.save(selectChunk); edited = true; }
  ... existing profile + evaluator.select(selectChunk) ...
```

`edited` is set before `select`, so a batch that the predicate empties is still restored. The
restore happens immediately before the pull, as in native, so the child always sees the selection
it published. `NodeLabelFilter` applies the same protocol to its ID chunk, only when that chunk is
not `FLAT`. The flat branch drops or passes the batch without writing a selection. Both state
objects are created in `createLocalState`; no `close()` change is needed, because the buffers are
heap scratch.

### D4. Generated regions

`GeneratedRegionState` creates one `SavedSelection` per domain that `publish()` refines, when the
state is constructed. `next()` then does the following:
- Before each pull, if the previous call published, it restores every refined domain's selection
  (next to the existing `savedMultiplicity` restore).
- After each pull, it saves every refined domain's selection.
- `publish()` marks the state as published.

A batch that fails or yields no rows publishes nothing (current behaviour), so it needs no restore.
The set of refined domains comes from the same data `publish()` iterates over, so the two cannot
drift apart.

### D5. Evidence

- **End to end** (`main` tests, next to `InMemoryQueriesTest`): a new `FilterAcrossFlattenTest`
  runs these queries over `csr-scan/csr-deletes-db` through both `Connection` and
  `InMemoryQueries` on `CsrDeletesInMemory.storage()`:
  - `WHERE a <> b` → 34;
  - `WHERE a.id < b.id` → 17;
  - `WHERE a.id > 3 AND a <> b` → 23. The `a.id > 3` conjunct makes the `a` selection `INDEXED`
    before `a <> b` runs. Live out-neighbours are m0 {1,2,4,5,6,7}, m1 {3,4}, m3 {4}, m4 {5},
    m6 {7,8}, which gives 20 + 1 + 0 + 0 + 2.

  The first two run under `CodegenOptions.Mode` `INTERPRETED`, `EAGER` and `TIERED`; see
  `CodegenModesTest` for how modes are selected. Tiered mode runs scalar for `tieredThreshold`
  executions, so the tiered case executes the statement past the threshold and asserts the count
  on both the scalar and the compiled executions. Every expected value comes from a hand count
  written in the test's comment. Where an expected value differs from this list after recounting,
  the recount wins.
- **Unit** (`processor`): `SavedSelectionTest` round-trips `ALL` (including `start > 0`),
  `INDEXED` and `BITMASK` selections, including empty and full-capacity ones, through
  save → overwrite → restore.
- **Operator level**: re-emitting one unflat batch under several flat tuples, for `Filter`,
  `NodeLabelFilter` and a generated region. Use a query when the planner produces the shape. For
  `NodeLabelFilter`, first find a plan with a `NODE_LABEL_FILTER` above a `FLATTEN`, using EXPLAIN
  over an in-memory catalog with two node tables. If the binder and planner cannot produce one
  today, test the operator directly with a hand-built child that replays one batch.
- **Allocation**: extend the existing `ExecutionAllocationBudgetTest` (or the processor-level
  allocation test it uses) with the filter-across-flatten query. Steady-state batches must stay
  within the per-batch budget.

## Risks / Trade-offs

- [The extra O(selected) copy per pulled batch for `INDEXED` and `BITMASK` inputs] → This is
  native's cost too. `ALL` is O(1) after D2. Task 4.2 runs one focused smoke comparison on the
  LDBC SF0.1 regression queries that filter (`make bench-run` with two queries) and reports it. It
  is not a full benchmark.
- [The restore runs against a chunk whose pool generation changed] → The chunks are the worker's
  fixed `worker.chunks()`, and `Skip` already restores the same way. The pool generation guard
  would fail loudly rather than corrupt anything.
- [A generated region refines a domain that `publish()` does not list] → D4 derives the restored
  domains from `publish()`'s own data. The eager and tiered end-to-end tests catch a miss.

## Open Questions

- `QueryPrimaryKeyLookup` reads only `lastPosition()` and does not write the key group's selection
  today, so it needs no restore. If task 1.1 finds a write, it gets the same protocol in this
  change; the task list stays the same.
