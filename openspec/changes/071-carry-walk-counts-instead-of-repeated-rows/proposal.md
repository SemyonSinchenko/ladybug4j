# Proposal

Draft stub from change 044 (2026-12-17); the maintainer places it in the order table.

Depends on: 044-deduplicate-and-parallelize-recursive-expansion (opt-in rule `DistinctRecursiveWalks`).

## Why

A walk extend emits one row per walk, and the frontier runtime already holds each level entry's walk count. 044 drops
the repeats only where every consumer ignores multiplicity. Row-counting consumers still pay for every repeat: LDBC-shaped
ic03 (`count(*)` per friend) and ic09 (plain rows under `ORDER BY ... LIMIT`). Native `v0.22.1` counts for the
benchmark person at SF1: `knows*1..2` reaches 6,462 persons through 21,268 walks; ic09's comment join yields
12,479,199 rows over 1,823,539 distinct comments. `attribution-044` (AWS r7i.4xlarge, C1E/C6 off, SF1, interpreted,
one round, indicative) puts the recursive expansion at 1 % of CPU or less and the joins and aggregates above it at the
rest. ic03 at 4 workers is 154 ms against native 123 ms with `BatchFlatMatches` on.

Evidence from 055: 055 attribution (2026-12-20; AWS host A, c7i.4xlarge, C1E/C6 off, 053 tree, interpreted, 1 worker,
warm, one profiled run per query, indicative), LDBC-shaped SF1: ic05 7,322 ms, of which the walk-repeating probe 3,676
ms and the `count(DISTINCT)` aggregate 3,515 ms over 7,535,940 one-row batches (77,431 probe rows); ic09 8,239 ms, of
which the walk-repeating probe 6,696 ms over 10,461,599 one-row batches (1,530,128 probe rows) feeding a top-k that
rejects 99.8 % of them (draft 079 attacks the same pipeline from the top-k side).

## What Changes

- Candidate: emit each level entry once with its walk count as a multiplicity the operators above carry (the result
  set's multiplicity, or a weight column), so `count(*)` and `sum` multiply by it and only operators that must
  repeat rows (a plain result, `LIMIT` over rows) expand it, at the latest point.
- Gate: ic03 and ic09 at 1 and 4 workers against native and the 044 tree, LDBC regression set unchanged within the
  noise band, four forks.

## Impact

`processor` (recursive extend, multiplicity through joins and aggregates), `planner` (factorization of multiplicity).
