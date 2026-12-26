# Proposal

Draft stub from change 138 (2026-12-25); the maintainer places it in the order table.

Depends on: 138-sample-closing-joins-for-closure-fractions (design D4, Gate).

## Why

With `ClosureSampleEstimates` under native costs (no `BatchAndByteJoinCost`), LSQB SF1 lsqb-q3 runs 5.4x slower at
1 worker and 19x at 8 workers than without the rule (AWS c7i host A, C1E/C6 off, interpreted, warm, one round,
session `z138-137-138`: 11,456 against 2,121 ms and 6,294 against 327 ms). With the triangle's closure corrected,
the join order joins the 1,081,028 triangle rows with `(country, city1)` on `country` alone. Independence misjudges
that skewed single-key join (111 countries, most persons in a few), so the plan builds a 131,569,598-row hash table
(about 19 GB at SF1, laptop profile in 138 D4). `DegreeMomentEstimates` with the closure rule loses the same way
(1.24 at 1 worker, 1.30 at 8). Correcting one estimate under native's cost profile exposes the next wrong one, the
class of loss recorded in 127 D4 and 133 D6.

## What Changes

- Candidate: an estimate for single-key equi-joins whose key has few distinct values, from per-value skew (the most
  frequent values of a join key, collected with the planner statistics) or from a sampled join size.
- Gate: `ClosureSampleEstimates` alone and with `DegreeMomentEstimates` no longer lose lsqb-q3 beyond noise, and the
  pairs of 138's gate keep their ratios.

## Impact

`optimizer` (cardinality estimator, planner statistics), `main` (statistics collection), optimizer cost-model spec.
