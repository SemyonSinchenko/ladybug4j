# Proposal

Draft stub from change 067 (2026-12-22); the maintainer places it in the order table.

Depends on: 042-group-spillable-state-arenas, 065-stop-aggregate-seal-thrash-under-small-shares.

## Why

With a spill directory and nothing spilled, LSQB SF1 q7 runs 1.22 and q8 1.19 of spilling off, LDBC-shaped ic01 1.27
and ic07 2.07 (AWS r7i host R, 4 workers, 4 GiB, 2 rounds; 067 design D1). JFR of q7 (067 design D2) puts 12.0 % of
the spilling-on samples in `SpillableConsumer.checkGrant`/`measure`, whose byte sums walk every worker partition and
chunk of a hash table (`HashTableConsumer.openBytes` 4.6 %, `batchGrowthBytes` 1.9 %) and every row buffer of an
accumulated table (`AccumulateConsumer.openBytes` 3.5 %; `RowBuffer.allocatedBytes` 9.9 % self), and 6.1 % in
`MemoryMetrics.recordCopy` (a shared `LongAdder` per `RowBuffer.append`), against 0.1 % with spilling off.

## What Changes

- Open and growth bytes of every spillable consumer kept as running sums, updated where a chunk is added, grown,
  sealed, spilled or reset, so a grant check is constant time; a debug assertion or test compares them with the walk.
- Recorded copies counted in worker-local primitives and merged at morsel or pipeline boundaries, as the hot-path
  rules require.
- The fixed-cost queries (ic01, ic07) profiled on and off; 042's shared-arena closes re-checked.
- Gate: spilling on within 10 % of spilling off at 4 GiB when nothing spills (LSQB q7, q8; LDBC-shaped ic01, ic07),
  seal and spill decisions unchanged in the spill test suites, 4 rounds with a noise cell.

## Impact

`common` (spill, memory metrics), `processor` (hash table, factorized table, row buffer).
