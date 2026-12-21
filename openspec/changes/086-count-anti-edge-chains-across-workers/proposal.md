# Proposal

Draft stub from change 056 (2026-12-20); the maintainer places it in the order table.

Depends on: 056-adapt-execution-to-observed-work (design D1).

## Why

`CountAntiEdgeChain` (LSQB q9: a two-hop chain whose closing edge must not exist, counted) computes its whole
count as one job the coordinator awaits (`runtime.run(morsels, 1, ...)`), while `CountExtendChain` splits its
counts into morsel jobs over `min(slots, morsels)` workers. At SF1 and 8 workers LSQB q9 takes 127.5 ms, of which
the operator 126.3 ms at 126.9 ms CPU (056 attribution: AWS host R, r7i.4xlarge, Temurin 25.0.4.1, the 054 tree, interpreted, 8 workers, 5 s warm-up then one profiled run per query, idle states not controlled, one session; indicative); native takes 111 ms (056 matrix, host A). Bound:
about 110 ms of 127 ms at 8 workers, if the middle-node range splits evenly.

## What Changes

- Candidate: the anti-edge count runs over morsels of middle nodes in `min(slots, morsels)` jobs, each with its own
  stamp array and partial count, summed by the coordinator; the CSR copies stay shared and read-only.
- Gate: LSQB q9 at 1, 4 and 8 workers against native and the same tree, noise cell, four forks; allocation-budget
  test for the per-job state.

## Impact

`processor` (`CountAntiEdgeChain`, `CountChainRuntime`).
