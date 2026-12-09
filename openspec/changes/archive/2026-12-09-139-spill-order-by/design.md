# Design

## Context

See proposal.md and its 2026-12-08 review. Change 137 supplies the grant protocol and spill files;
change 138 adds the first consumer (the aggregate) and the protocol refinements its tests forced
(open runs within half the fair share, seals only for the open run, query-limit denials that wait
for spills in flight), plus spillable scopes and the row-buffer spill form
(`RowBuffer.addSpillFields`, `describe`, `restore`) that this change reuses.

The order-by state after change 138:

- **One run per worker.** A full sort's worker appends rows into one `SortRun`: an unsorted record
  column (one `OrderKeys` record per row, whose suffix is the row number), an `int64` weight column,
  the payload row buffer, and per unflat payload group a row buffer of tuples with `int64` offsets.
  `combine` sorts the run (records only) and publishes it.
- **One merge.** `OrderByScan` merges the published runs with a loser tree, reading each run's
  records in sorted order and its other columns by row number, and releases a run when it is
  exhausted. The scan is single-threaded.
- **Top-k** reduces its run to `max(10 240, 2 × (skip + limit))` rows with `SortRun.compact`, which
  builds a physically sorted copy.

## Goals / Non-Goals

**Goals:**
- A full sort completes under a configured spill directory when its state exceeds its grants, with
  the rows, null placement, window and tie contract of the in-memory sort, and factorized payloads
  kept factorized.
- With spilling off, behaviour and steady-state cost stay as today.

**Non-Goals:**
- Spilling top-k, whose state is bounded.
- Sort code generation (change 136 design D2).

## Decisions

### D1. One consumer per full-sort worker; runs are sorted blocks

Each full-sort worker registers an `OrderByConsumer` when the execution spills. Its open run is the
worker's current `SortRun`; `openBytes()` is that run's allocated bytes and `batchGrowthBytes()` the
bytes one batch may add (record, weight and offsets doubling at the run's capacity, plus one batch's
payload bytes at the run's average row size).

`seal()` on the owner thread sorts the open run and copies it, in sorted order, into **blocks** of
at most `4 × vector capacity` rows, each a physically sorted `SortRun` whose row numbers are its
record order (`SortRun.compactBlocks`, built on the existing compaction); the unsorted run is then
closed. The blocks of one seal form one `SortedRun`, a spillable run. A worker starts a new open run
after a seal. The copy holds at most twice the open run, which the half-fair-share rule keeps within
the fair share.

`combine` seals the rest, so every published run is a `SortedRun`. Without spilling, `combine` keeps
today's path: one sorted run, read in place.

*Alternative:* spill the sorted run in append order with its sorted records. Rejected: the merge
would need the whole payload of a spilled run resident to read rows by row number.

### D2. Spill file of a sorted run

One Arrow IPC stream per run, one record batch per block: `records` as `fixed_size_binary(record
bytes)`, `weights` as `int64`, the payload columns in the row-buffer spill form of change 138, and per
unflat payload group a `large_list` over the block's `int64` list offsets whose child is a struct of
the group's columns in the same form. Every buffer is a slice of the block's own segments.

### D3. Merge over block cursors

The merge's sources are the published runs; each source is a sequence of blocks with one resident
block. When a source's block is exhausted and more follow, the merge stops taking rows for the
current output batch; before the next batch, the exhausted block is released (dropped, or its
read-back memory freed) and the next block is pinned or read back, and the loser tree replays that
source. A row in progress (a weight repeated over batches, a cut factorized row) keeps its block until
it is emitted. A run that is in memory is pinned for the merge, so no thread spills it while the
merge reads it.

### D4. Bounded fan-in: merge passes

A merge holds one block per source. When the sources' largest blocks do not fit the scan's room
(the sort's consumers' grants), the scan first merges sources in groups of `F` into new spilled runs,
where `F` is the room over twice the largest block, at least 2, until the remaining sources fit. A
pass writes its output block by block to one spill file, so it holds `F` input blocks and one output
block. The pass's output runs belong to the operator's spill state and count in its profile.

### D5. Ownership and cleanup

As in change 138 D7: runs are dropped, waiting for a spill in progress, before the state that holds
their memory closes; the scan releases blocks as it goes and the shared state drops what remains on
every path.

### D6. Profile

`SPILLED_BYTES`, `SPILLED_RUNS`, `STOLEN_RUNS`, `SPILL_READ_BACK_BYTES` (change 138), and
`SPILL_MERGE_PASSES` counting merge passes; the JFR spill-run event of change 138.

### D7. What the forced-spill tests changed

- **Growth at doubling.** A `SortRun` doubles every column when it fills, and allocates the new
  buffers before it frees the old ones, so its batch growth bound is twice its allocated bytes when
  the next batch passes its capacity, and twice one batch's payload bytes otherwise (strings and
  nested children double on their own). Without that, a worker doubled a large open run past the
  query limit with nothing sealed to steal.
- **Merge room from what is free.** The scan opened one block of every run at once and found the
  grants stale: the memory they promised was held by runs pinned in memory. The merge's room is now
  the smaller of the sort's grants and what the query could admit if its in-memory runs were
  spilled, halved for read-back copies and output batches. In-memory runs are spilled, largest
  first, until the runs left in memory and one block of every spilled run fit; merge passes follow
  when that is still too much.

### D8. Gates

Run on host C together with change 138's tree. `checkFormat` passes. `check` fails only in
`checkDatasetManifest`, which also fails on a clean HEAD, and in `ResultDrainTest` and
`PipelineExecutionTest`'s generated filters below a limit, both already recorded as flaky under full
load. `pythonTest` passes alone (839 tests). The order-by, sort, spill and architecture tests pass.
No performance smoke was run: with spilling off, the full sort's per-batch work gains one null check,
and its combine, scan and top-k paths are unchanged.

## Risks / Trade-offs

- [Sealing copies the run once more] → The copy is the external sort's run formation; it happens
  only with spilling on and is counted as a compaction.
- [Merge passes read and write every run of a pass once more] → Only when the sources' blocks do not
  fit the room together.

## Migration Plan

None.

## Open Questions

None.
