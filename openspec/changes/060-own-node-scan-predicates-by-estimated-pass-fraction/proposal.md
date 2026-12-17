# Proposal

Draft stub from change 037 (2026-12-17); the maintainer places it in the order table.

Depends on: 037-fuse-filter-then-lazy-decode (node-scan ownership rule).

## Why

037 lets a node scan own its predicates only when they read every property it decodes (design D2). Owning them
everywhere was measured as a prototype (AWS host C, c7i, scenario `medium`, eager, three interleaved rounds):
geomean 0.96 at 1 worker and 0.88 at 8 against sampled kernels, with `node-int128-filter` at 0.66 and `node-double`
at 0.84, but an unselective conjunct (`score > 0.1` with three projected sums, `u1`) lost 1.21-1.25x, because an
owned predicate gathers the other columns at most rows instead of decoding them contiguously after sampling has
stopped. The prototype was fair for the rule it tested (same kernels, same decode); it shows the win depends on
the pass fraction, not that ownership loses.

## What Changes

- Own node-scan predicates whose estimated pass fraction (the scan predicate estimate) is below a threshold, or
  switch an owned scan to contiguous decode per batch from the exact survivor count, chosen per batch.
- Gate: the own-all prototype's wins kept and `u1`/`u4` within noise, on the scenario set and LDBC SF1 at 1 and 8
  workers, with a HEAD-vs-HEAD noise cell and four forks.

## Impact

`processor` physical mapper and node scan; `storage` lazy decode.
