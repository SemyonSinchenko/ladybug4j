# Proposal

Draft stub from change 091 (2026-12-23); the maintainer places it in the order table.

Depends on: 069-batch-bound-nodes-through-chained-flat-extends, 091-batch-bound-nodes-and-narrow-the-first-header-window.

## Why

LSQB SF1 q4 runs at 2.56 times native at 1 worker (233 ms against 91 ms) and 2.49 at 8 (32.2 against 13.0 ms) on
AWS c7i host C (C1E/C6 off, interpreted, 4 rounds, 3-4 forks per cell, git tree of 2026-12-23). 091 measured the
first CSR header window lever (window 2 instead of 16): q4 0.97 at 1 worker and 0.99 at 8 against a noise twin at
1.00, so the window is not q4's cost. Its CPU profile (same host, 1 worker, async-profiler over 20 s warm, one
profiled run, indicative) puts 96.7 % inclusive in `ScanRelTable$LocalState.nextPerBoundNode`, and the largest share
is the per-bound-node setup: `RelTableScanState.init` 16.2 % (12.5 % self: capture, the one-element order and the
bound view per call), `singleHeader` 16.7 %, `decodeNodeWindow` 13.8 %, against 27.2 % in contiguous value decoding.

## What Changes

- A chained flat extend reads the neighbours of several bound nodes per batch, with a per-row parent index, so
  `init`, the header windows and the decoder setup amortize over the batch (069's first candidate). Design its parent
  index against `PackedChildSlices` and the flat-probe batching of 043; every consumer of the extend's bound group
  sees a different factorization, so the planner's factorization of chained extends changes with it.
- Gate: LSQB SF1 q4 below 2.0 of native at 1, 4 and 8 workers, 4 rounds with a noise twin; no LSQB or LDBC
  regression-set query worse than the noise band.

## Impact

`storage` (CSR scan state), `processor` (extend, flatten), `planner` (factorization of chained extends).
