# Proposal

Draft stub from change 115 (2026-12-24); the maintainer places it in the order table.

Depends on: 095 (sparse semi masks), 115-keep-semi-masked-node-scans-in-whole-groups (design D1, Gate).

## Why

A semi mask over a table of at least 512 bitmap words starts as a sorted list of offsets (095) and turns into a
bitmap once it holds more than `min(1024, words / 8)` entries (`SemiMask.mask`, `toBitmap`). LDBC SF1 regression q02
and q12 mark 2,364 and 3,229 offsets, so their masks always end as bitmaps after filling, copying and releasing a
list first. Change 115's gate (AWS c7i, C1E/C6 off, interpreted, two rounds, same session, noise twin geomean
1.002-1.005) measured head / bitmap-from-the-start (`noSparseMasks` scratch switch): q02 1.05 at 4 workers and 1.03
at 8, q12 1.01 and 1.01. The list phase costs q02, a 0.4 ms query, 3-5 %.

## What Changes

- Attribute q02's difference by exact counters: masks built per query and per worker, list allocations, conversions
  and unions of sparse into bitmap masks.
- Candidate: choose the starting form from the planner's estimate of the marked offsets (the build side's
  cardinality), so a mask expected to pass the list cap starts as a bitmap; the list stays for masks expected to be
  small.
- Gate: q02 and q12 at 4 and 8 workers at or below the bitmap-from-the-start cell, and the queries whose masks
  stay sparse (095's gate queries) no slower than the head beyond the noise twin; four forks.

## Impact

`storage` `SemiMask` (starting form), `processor` mask creation (the estimate passed in).
